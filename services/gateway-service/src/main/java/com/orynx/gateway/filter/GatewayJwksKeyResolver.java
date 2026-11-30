package com.orynx.gateway.filter;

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
 * Step 39: Thread-safe, SSRF-hardened JWKS public key resolver and bounded-TTL cache
 * for gateway-service with refresh throttling to prevent unknown-kid abuse.
 */
@Slf4j
public class GatewayJwksKeyResolver {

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

    public GatewayJwksKeyResolver(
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

        // Refresh if cache expired or unknown kid, subject to minRefreshIntervalMs cooldown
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
                log.warn("JWKS fetch failed with HTTP status={}", resp.statusCode());
                recordRefresh("failure");
                return;
            }
            Map<String, RSAPublicKey> parsed = parseJwksJson(resp.body());
            if (parsed.isEmpty()) {
                log.warn("JWKS response contained zero valid RS256 public keys");
                recordRefresh("failure");
                return;
            }
            cachedKeys.set(Collections.unmodifiableMap(parsed));
            lastFetchMs.set(System.currentTimeMillis());
            recordRefresh("success");
        } catch (Exception ex) {
            log.warn("JWKS fetch error from {}: {}", jwksUri.getHost(), ex.getMessage());
            recordRefresh("failure");
        }
    }

    static URI validateJwksUri(String raw, Set<String> allowedHosts) {
        URI uri = URI.create(raw);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalStateException("JWKS URI must use http or https scheme");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalStateException("JWKS URI must not contain embedded credentials");
        }
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (host.isBlank()) {
            throw new IllegalStateException("JWKS URI must contain a valid host");
        }
        if (allowedHosts.isEmpty()) {
            throw new IllegalStateException("JWKS allowed-hosts must not be empty when jwks-uri is configured");
        }
        if (!allowedHosts.contains(host)) {
            throw new IllegalStateException("JWKS URI host '" + host + "' is not in allowed hosts");
        }
        return uri;
    }

    private Map<String, RSAPublicKey> parseJwksJson(String json) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode keysNode = root != null ? root.get("keys") : null;
        if (keysNode == null || !keysNode.isArray()) {
            return Collections.emptyMap();
        }
        Map<String, RSAPublicKey> result = new LinkedHashMap<>();
        for (JsonNode node : keysNode) {
            String kty = textOrNull(node, "kty");
            String kid = textOrNull(node, "kid");
            String alg = textOrNull(node, "alg");
            String use = textOrNull(node, "use");
            String nStr = textOrNull(node, "n");
            String eStr = textOrNull(node, "e");
            if (!"RSA".equals(kty) || kid == null || kid.isBlank() || nStr == null || eStr == null) {
                continue;
            }
            if (alg != null && !"RS256".equals(alg)) {
                continue;
            }
            if (use != null && !"sig".equals(use)) {
                continue;
            }
            // Reject any key object that attempts to include private key parameters
            if (node.has("d") || node.has("p") || node.has("q")) {
                log.warn("Rejected JWK containing private key parameters for kid={}", kid);
                continue;
            }
            try {
                BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(nStr));
                BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(eStr));
                if (n.bitLength() < MIN_RSA_KEY_BITS) {
                    continue;
                }
                RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                        .generatePublic(new RSAPublicKeySpec(n, e));
                result.put(kid.trim(), pub);
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static RSAPublicKey parseRsaPublicKeyPem(String pem) {
        try {
            String normalized = pem.replace("\\n", "\n")
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(normalized);
            PublicKey pk = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            if (!(pk instanceof RSAPublicKey rsaPub) || rsaPub.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
                throw new IllegalStateException("Static public key must be RSA >= " + MIN_RSA_KEY_BITS + " bits");
            }
            return rsaPub;
        } catch (IllegalArgumentException | InvalidKeySpecException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Invalid static RSA public key PEM", ex);
        }
    }

    private static Set<String> parseAllowedHosts(String csv) {
        if (csv == null || csv.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> set = ConcurrentHashMap.newKeySet();
        for (String part : csv.split(",")) {
            if (!part.isBlank()) {
                set.add(part.trim().toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private void recordRefresh(String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwks.refresh")
                    .tag("service", "gateway-service")
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
