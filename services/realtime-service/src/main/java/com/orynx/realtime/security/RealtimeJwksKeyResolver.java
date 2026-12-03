package com.orynx.realtime.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe, SSRF-hardened JWKS public key resolver and bounded-TTL cache
 * for realtime-service (parity with orchestrator-service Step 39).
 */
@Slf4j
public class RealtimeJwksKeyResolver {

    public static final int MIN_RSA_KEY_BITS = 2048;

    private final URI jwksUri;
    private final Set<String> allowedHosts;
    private final long cacheTtlMs;
    private final long minRefreshIntervalMs;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MeterRegistry meterRegistry;

    private final AtomicReference<Map<String, RSAPublicKey>> cachedKeys = new AtomicReference<>(Collections.emptyMap());
    private final AtomicLong lastFetchMs = new AtomicLong(0L);
    private final AtomicLong lastRefreshAttemptMs = new AtomicLong(0L);
    private final Map<String, RSAPublicKey> staticKeys = new ConcurrentHashMap<>();

    public RealtimeJwksKeyResolver(
            String jwksUriString,
            String allowedHostsCsv,
            long cacheTtlSeconds,
            long minRefreshIntervalSeconds,
            String staticPublicKeyPem,
            String staticKid,
            MeterRegistry meterRegistry
    ) {
        this.allowedHosts = parseAllowedHosts(allowedHostsCsv);
        this.jwksUri = (jwksUriString != null && !jwksUriString.isBlank())
                ? validateJwksUri(jwksUriString.trim(), this.allowedHosts)
                : null;
        this.cacheTtlMs = Math.max(10L, cacheTtlSeconds) * 1000L;
        this.minRefreshIntervalMs = Math.max(1L, minRefreshIntervalSeconds) * 1000L;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.meterRegistry = meterRegistry;

        if (staticPublicKeyPem != null && !staticPublicKeyPem.isBlank()) {
            String kid = (staticKid != null && !staticKid.isBlank()) ? staticKid.trim() : "orynx-key-1";
            staticKeys.put(kid, parseRsaPublicKeyPem(staticPublicKeyPem));
        }
    }

    public void registerStaticKey(String kid, RSAPublicKey publicKey) {
        if (kid != null && !kid.isBlank() && publicKey != null) {
            staticKeys.put(kid.trim(), publicKey);
        }
    }

    public RSAPublicKey resolveKey(String kid) {
        if (kid == null || kid.isBlank()) {
            return null;
        }
        String trimmedKid = kid.trim();
        RSAPublicKey staticKey = staticKeys.get(trimmedKid);
        if (staticKey != null) {
            return staticKey;
        }
        if (jwksUri == null) {
            return null;
        }

        long now = System.currentTimeMillis();
        Map<String, RSAPublicKey> current = cachedKeys.get();
        boolean cacheExpired = (now - lastFetchMs.get()) >= cacheTtlMs;
        RSAPublicKey found = current.get(trimmedKid);

        if (found != null && !cacheExpired) {
            return found;
        }

        refreshIfAllowed(now);
        return cachedKeys.get().get(trimmedKid);
    }

    private void refreshIfAllowed(long now) {
        long prevAttempt = lastRefreshAttemptMs.get();
        if ((now - prevAttempt) < minRefreshIntervalMs) {
            recordRefresh("throttled");
            return;
        }
        if (!lastRefreshAttemptMs.compareAndSet(prevAttempt, now)) {
            recordRefresh("throttled");
            return;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(jwksUri)
                    .GET()
                    .timeout(Duration.ofSeconds(3))
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                log.warn("JWKS fetch failed with HTTP status {} from {}", resp.statusCode(), jwksUri);
                recordRefresh("error");
                return;
            }
            Map<String, RSAPublicKey> parsed = parseJwksJson(resp.body());
            if (!parsed.isEmpty()) {
                cachedKeys.set(Collections.unmodifiableMap(parsed));
                lastFetchMs.set(now);
                recordRefresh("success");
            } else {
                recordRefresh("empty");
            }
        } catch (Exception ex) {
            log.warn("JWKS fetch error from {}: {}", jwksUri, ex.getMessage());
            recordRefresh("error");
        }
    }

    private Map<String, RSAPublicKey> parseJwksJson(String body) throws Exception {
        JsonNode root = objectMapper.readTree(body);
        JsonNode keys = root.path("keys");
        if (!keys.isArray()) {
            return Collections.emptyMap();
        }
        Map<String, RSAPublicKey> result = new LinkedHashMap<>();
        for (JsonNode jwk : keys) {
            if (!"RSA".equals(jwk.path("kty").asText())) {
                continue;
            }
            String kid = jwk.path("kid").asText(null);
            String n = jwk.path("n").asText(null);
            String e = jwk.path("e").asText(null);
            if (kid == null || kid.isBlank() || n == null || e == null) {
                continue;
            }
            BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
            BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
            RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(modulus, exponent));
            if (pub.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
                log.warn("Skipping weak RSA JWK kid={} ({} bits)", kid, pub.getModulus().bitLength());
                continue;
            }
            result.put(kid.trim(), pub);
        }
        return result;
    }

    private static Set<String> parseAllowedHosts(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of("auth-service", "localhost", "127.0.0.1");
        }
        Set<String> hosts = ConcurrentHashMap.newKeySet();
        for (String part : csv.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return Collections.unmodifiableSet(hosts);
    }

    private static URI validateJwksUri(String rawUri, Set<String> allowedHosts) {
        URI uri = URI.create(rawUri);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("JWKS URI scheme must be http or https");
        }
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (host.isEmpty() || !allowedHosts.contains(host)) {
            throw new IllegalArgumentException("JWKS URI host is not in allowedHosts: " + host);
        }
        return uri;
    }

    private static RSAPublicKey parseRsaPublicKeyPem(String pem) {
        try {
            String normalized = pem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] decoded = Base64.getDecoder().decode(normalized);
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(decoded));
            if (!(key instanceof RSAPublicKey rsaKey) || rsaKey.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
                throw new IllegalArgumentException("Static RSA public key must be >= " + MIN_RSA_KEY_BITS + " bits");
            }
            return rsaKey;
        } catch (NoSuchAlgorithmException | InvalidKeySpecException ex) {
            throw new IllegalArgumentException("Failed to parse static RSA public key PEM", ex);
        }
    }

    private void recordRefresh(String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.jwks.refresh")
                    .tag("service", "realtime-service")
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
