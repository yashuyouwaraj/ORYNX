package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.secrets.SecretCipher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Microsoft Entra ID OAuth 2.0 authorization, CSRF state signing/verification,
 * token exchange, and automatic refresh for OneDrive & Excel (Microsoft Graph).
 */
@Service
@Slf4j
public class MicrosoftOAuthService {

    public record OAuthStatePayload(Long userId, String tenantId, long expiresAtEpochSec, String nonce) {}

    public record OAuthTokenResult(
            String accessToken,
            String refreshToken,
            Instant expiresAt,
            List<String> scopes,
            String tenantId
    ) {}

    public record OAuthConfigStatus(
            boolean configured,
            List<String> missingVariables,
            String tenantId,
            String redirectUri,
            String frontendRedirectUrl
    ) {}

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    public static final List<String> LEAST_PRIVILEGE_SCOPES = List.of(
            "Files.ReadWrite",
            "User.Read",
            "offline_access"
    );

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final String clientId;
    private final String clientSecret;
    private final String tenantId;
    private final String redirectUri;
    private final String frontendRedirectBase;
    private final String stateSecret;
    private final ConnectorCredentialService credentialService;
    private final ConnectorConnectionRepository connectionRepository;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> consumedNonces = new java.util.concurrent.ConcurrentHashMap<>();
    private org.springframework.data.redis.core.StringRedisTemplate redisTemplate;
    private boolean requireSharedReplayStore;
    private HttpExecutor httpExecutor;

    @Autowired(required = false)
    void setRedisTemplate(org.springframework.data.redis.core.StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Autowired(required = false)
    void setReplayStoreConfig(
            @Value("${orynx.connectors.oauth.require-shared-replay-store:false}") boolean explicitRequire,
            @Value("${spring.profiles.active:}") String activeProfiles
    ) {
        String p = activeProfiles == null ? "" : activeProfiles.toLowerCase(Locale.ROOT);
        this.requireSharedReplayStore = explicitRequire
                || p.contains("prod")
                || p.contains("staging")
                || p.contains("docker");
    }

    void setRequireSharedReplayStore(boolean requireSharedReplayStore) {
        this.requireSharedReplayStore = requireSharedReplayStore;
    }

    public MicrosoftOAuthService(
            String clientId,
            String clientSecret,
            String tenantId,
            String redirectUri,
            String stateSecret,
            ConnectorCredentialService credentialService,
            ConnectorConnectionRepository connectionRepository
    ) {
        this(clientId, clientSecret, tenantId, redirectUri, "http://localhost:3000/integrations", stateSecret, credentialService, connectionRepository);
    }

    @Autowired
    public MicrosoftOAuthService(
            @Value("${orynx.connectors.microsoft.client-id:}") String clientId,
            @Value("${orynx.connectors.microsoft.client-secret:}") String clientSecret,
            @Value("${orynx.connectors.microsoft.tenant-id:common}") String tenantId,
            @Value("${orynx.connectors.microsoft.redirect-uri:http://localhost:8080/api/v1/connectors/oauth/microsoft/callback}") String redirectUri,
            @Value("${orynx.connectors.frontend-redirect-url:http://localhost:3000/integrations}") String frontendRedirectBase,
            @Value("${orynx.connectors.oauth-state-secret:orynx-dev-oauth-state-secret-change-in-prod}") String stateSecret,
            ConnectorCredentialService credentialService,
            ConnectorConnectionRepository connectionRepository
    ) {
        this.clientId = clientId != null ? clientId.trim() : "";
        this.clientSecret = clientSecret != null ? clientSecret.trim() : "";
        this.tenantId = (tenantId != null && !tenantId.isBlank()) ? tenantId.trim() : "common";
        this.redirectUri = redirectUri != null ? redirectUri.trim() : "";
        this.frontendRedirectBase = frontendRedirectBase != null ? frontendRedirectBase.trim() : "";
        this.stateSecret = stateSecret != null ? stateSecret.trim() : "";
        this.credentialService = credentialService;
        this.connectionRepository = connectionRepository;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    public boolean isConfigured() {
        return !clientId.isBlank() && !clientSecret.isBlank() && !redirectUri.isBlank();
    }

    public String getFrontendRedirectBase() {
        return frontendRedirectBase;
    }

    public OAuthConfigStatus getOAuthConfigurationStatus() {
        List<String> missing = new ArrayList<>();
        if (clientId.isBlank()) missing.add("ORYNX_MICROSOFT_CLIENT_ID");
        if (clientSecret.isBlank()) missing.add("ORYNX_MICROSOFT_CLIENT_SECRET");
        if (redirectUri.isBlank()) missing.add("ORYNX_MICROSOFT_REDIRECT_URI");
        return new OAuthConfigStatus(missing.isEmpty(), missing, tenantId, redirectUri, frontendRedirectBase);
    }

    public String buildAuthorizationUrl(Long userId) {
        if (!isConfigured()) {
            throw new ConnectorValidationException("Microsoft OAuth is not configured (missing client-id/client-secret)");
        }
        String state = signState(userId, tenantId, Instant.now().plusSeconds(600).getEpochSecond());
        String scope = String.join(" ", LEAST_PRIVILEGE_SCOPES);
        return "https://login.microsoftonline.com/" + enc(tenantId) + "/oauth2/v2.0/authorize"
                + "?client_id=" + enc(clientId)
                + "&response_type=code"
                + "&redirect_uri=" + enc(redirectUri)
                + "&response_mode=query"
                + "&scope=" + enc(scope)
                + "&state=" + enc(state);
    }

    public String signState(Long userId, String tid, long expiresAtEpochSec) {
        byte[] nonceBytes = new byte[12];
        SECURE_RANDOM.nextBytes(nonceBytes);
        String nonce = HexFormat.of().formatHex(nonceBytes);
        String raw = userId + "|" + tid + "|" + expiresAtEpochSec + "|" + nonce;
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        String sig = hmac(payload);
        return payload + "." + sig;
    }

    public OAuthStatePayload verifyState(String state) {
        if (state == null || !state.contains(".")) {
            throw new ConnectorUnauthorizedException("Malformed Microsoft OAuth state");
        }
        String[] parts = state.split("\\.", 2);
        String expected = hmac(parts[0]);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), parts[1].getBytes(StandardCharsets.UTF_8))) {
            throw new ConnectorUnauthorizedException("Invalid Microsoft OAuth state signature");
        }
        Long userId;
        String tid;
        long exp;
        String nonce;
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String[] fields = decoded.split("\\|", 4);
            if (fields.length != 4) {
                throw new ConnectorUnauthorizedException("Malformed Microsoft OAuth state payload");
            }
            userId = Long.parseLong(fields[0]);
            tid = fields[1];
            exp = Long.parseLong(fields[2]);
            nonce = fields[3];
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new ConnectorUnauthorizedException("Malformed Microsoft OAuth state payload");
        }
        if (Instant.now().getEpochSecond() > exp) {
            throw new ConnectorUnauthorizedException("Microsoft OAuth state has expired");
        }
        return new OAuthStatePayload(userId, tid, exp, nonce);
    }

    /**
     * Verifies signature, expiry, and consumes the nonce so a callback state cannot be replayed.
     * Uses atomic Redis SET NX EX when Redis is available for multi-instance replay protection (fail-closed on Redis error).
     */
    public OAuthStatePayload verifyAndConsumeState(String state) {
        OAuthStatePayload payload = verifyState(state);
        long now = Instant.now().getEpochSecond();
        if (redisTemplate != null) {
            long ttlSec = Math.max(1L, payload.expiresAtEpochSec() - now);
            String key = "orynx:oauth:state:nonce:microsoft:" + sha256Hex(payload.nonce());
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(ttlSec));
                if (!Boolean.TRUE.equals(acquired)) {
                    throw new ConnectorUnauthorizedException("Microsoft OAuth state has already been used");
                }
                return payload;
            } catch (ConnectorUnauthorizedException e) {
                throw e;
            } catch (Exception e) {
                log.error("Failed to check Microsoft OAuth state nonce in Redis: {}", sanitizeError(e.getMessage()));
                throw new ConnectorUnauthorizedException("Microsoft OAuth state replay protection unavailable");
            }
        }
        if (requireSharedReplayStore && redisTemplate == null) {
            throw new ConnectorUnauthorizedException("Shared Microsoft OAuth state replay store is required in production/staging");
        }
        consumedNonces.entrySet().removeIf(e -> e.getValue() < now);
        if (consumedNonces.size() >= 10_000) {
            throw new ConnectorUnauthorizedException("Microsoft OAuth state replay cache saturated");
        }
        if (consumedNonces.putIfAbsent(payload.nonce(), payload.expiresAtEpochSec()) != null) {
            throw new ConnectorUnauthorizedException("Microsoft OAuth state has already been used");
        }
        return payload;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public OAuthTokenResult exchangeAuthorizationCode(String code) {
        if (code == null || code.isBlank()) {
            throw new ConnectorValidationException("Authorization code is required");
        }
        String form = "client_id=" + enc(clientId)
                + "&client_secret=" + enc(clientSecret)
                + "&grant_type=authorization_code"
                + "&code=" + enc(code.trim())
                + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc(String.join(" ", LEAST_PRIVILEGE_SCOPES));
        return postTokenForm(form);
    }

    public String getValidAccessToken(ConnectorConnection connection) {
        Map<String, Object> creds = credentialService.decryptCredentials(connection);
        String accessToken = Objects.toString(creds.get("accessToken"), "").trim();
        String refreshToken = Objects.toString(creds.get("refreshToken"), "").trim();
        Instant expiresAt = connection.getTokenExpiresAt();
        if (!accessToken.isBlank() && (expiresAt == null || expiresAt.isAfter(Instant.now().plusSeconds(60)))) {
            return accessToken;
        }
        if (refreshToken.isBlank()) {
            if (!accessToken.isBlank()) return accessToken;
            throw new ConnectorUnauthorizedException("Microsoft connection lacks valid access/refresh token");
        }
        String form = "client_id=" + enc(clientId)
                + "&client_secret=" + enc(clientSecret)
                + "&grant_type=refresh_token"
                + "&refresh_token=" + enc(refreshToken)
                + "&scope=" + enc(String.join(" ", LEAST_PRIVILEGE_SCOPES));
        OAuthTokenResult refreshed = postTokenForm(form);
        Map<String, Object> updatedCreds = new LinkedHashMap<>(creds);
        updatedCreds.put("accessToken", refreshed.accessToken());
        if (refreshed.refreshToken() != null && !refreshed.refreshToken().isBlank()) {
            updatedCreds.put("refreshToken", refreshed.refreshToken());
        }
        SecretCipher.EncryptedPayload encPayload = credentialService.encryptCredentials(updatedCreds);
        connection.setCredentialsCiphertext(encPayload.ciphertextBase64());
        connection.setCredentialsIv(encPayload.ivBase64());
        connection.setCredentialsKeyVersion(encPayload.keyVersion());
        connection.setTokenExpiresAt(refreshed.expiresAt());
        connection.setLastRefreshedAt(Instant.now());
        connection.setStatus(ConnectorConnectionStatus.ACTIVE);
        connection.setLastError(null);
        connectionRepository.save(connection);
        return refreshed.accessToken();
    }

    private OAuthTokenResult postTokenForm(String formBody) {
        try {
            String url = "https://login.microsoftonline.com/" + enc(tenantId) + "/oauth2/v2.0/token";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpExecutor.send(req);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new ConnectorUnauthorizedException("Microsoft token endpoint returned HTTP " + resp.statusCode());
            }
            Map<String, Object> body = JSON_MAPPER.readValue(resp.body(), MAP_TYPE);
            String accessToken = Objects.toString(body.get("access_token"), "").trim();
            if (accessToken.isBlank()) {
                throw new ConnectorUnauthorizedException("Microsoft token response missing access_token");
            }
            String refreshToken = body.get("refresh_token") != null ? String.valueOf(body.get("refresh_token")) : null;
            long expiresIn = body.get("expires_in") instanceof Number n ? n.longValue() : 3600L;
            String scopeStr = Objects.toString(body.get("scope"), "");
            List<String> scopes = scopeStr.isBlank()
                    ? LEAST_PRIVILEGE_SCOPES
                    : Arrays.stream(scopeStr.split("\\s+")).filter(s -> !s.isBlank()).toList();
            return new OAuthTokenResult(accessToken, refreshToken, Instant.now().plusSeconds(expiresIn), scopes, tenantId);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Microsoft OAuth token request failed: " + e.getMessage(), e);
        }
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stateSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign Microsoft OAuth state", e);
        }
    }

    private static String enc(String val) {
        return URLEncoder.encode(val, StandardCharsets.UTF_8);
    }

    private static String sanitizeError(String msg) {
        if (msg == null) return "unknown";
        String single = msg.replaceAll("[\\r\\n]+", " ");
        return single.length() <= 200 ? single : single.substring(0, 200);
    }
}
