package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
 * Real Google OAuth 2.0 authorization, CSRF state signing/verification, token exchange,
 * automatic refresh, and revocation for Gmail, Google Sheets, and Google Drive connectors.
 */
@Service
@Slf4j
public class GoogleOAuthService {

    public record OAuthStatePayload(Long userId, ConnectorProviderType provider, long expiresAtEpochSec, String nonce) {}

    public record OAuthTokenResult(
            String accessToken,
            String refreshToken,
            Instant expiresAt,
            List<String> scopes,
            String email,
            String externalAccountId
    ) {}

    public record OAuthConfigStatus(
            boolean configured,
            List<String> missingVariables,
            String redirectUri,
            String frontendRedirectUrl
    ) {}

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private static final String GOOGLE_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    private static final String GOOGLE_REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke";
    private static final String GOOGLE_USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v2/userinfo";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String stateSecret;
    private final String frontendRedirectBase;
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

    @Autowired
    public GoogleOAuthService(
            @Value("${orynx.connectors.google.client-id:}") String clientId,
            @Value("${orynx.connectors.google.client-secret:}") String clientSecret,
            @Value("${orynx.connectors.google.redirect-uri:http://localhost:8080/api/v1/connectors/oauth/google/callback}") String redirectUri,
            @Value("${orynx.connectors.oauth-state-secret:orynx-dev-oauth-state-secret-change-in-prod}") String stateSecret,
            @Value("${orynx.connectors.frontend-redirect-url:http://localhost:3000/integrations}") String frontendRedirectBase,
            ConnectorCredentialService credentialService,
            ConnectorConnectionRepository connectionRepository
    ) {
        this.clientId = clientId != null ? clientId.trim() : "";
        this.clientSecret = clientSecret != null ? clientSecret.trim() : "";
        this.redirectUri = redirectUri != null ? redirectUri.trim() : "";
        this.stateSecret = stateSecret != null ? stateSecret.trim() : "";
        this.frontendRedirectBase = frontendRedirectBase != null ? frontendRedirectBase.trim() : "";
        this.credentialService = credentialService;
        this.connectionRepository = connectionRepository;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    // Package-private for deterministic testing without live Google network calls
    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    public boolean isGoogleProvider(ConnectorProviderType provider) {
        return provider == ConnectorProviderType.GMAIL
                || provider == ConnectorProviderType.GOOGLE_SHEETS
                || provider == ConnectorProviderType.GOOGLE_DRIVE;
    }

    public List<String> leastPrivilegeScopes(ConnectorProviderType provider) {
        return switch (provider) {
            case GMAIL -> List.of(
                    "https://www.googleapis.com/auth/gmail.readonly",
                    "https://www.googleapis.com/auth/gmail.send",
                    "https://www.googleapis.com/auth/userinfo.email"
            );
            case GOOGLE_SHEETS -> List.of(
                    "https://www.googleapis.com/auth/spreadsheets",
                    "https://www.googleapis.com/auth/userinfo.email"
            );
            case GOOGLE_DRIVE -> List.of(
                    "https://www.googleapis.com/auth/drive.file",
                    "https://www.googleapis.com/auth/userinfo.email"
            );
            default -> throw new ConnectorValidationException("Provider does not use Google OAuth: " + provider);
        };
    }

    public OAuthConfigStatus getOAuthConfigurationStatus() {
        List<String> missing = new ArrayList<>();
        if (clientId.isBlank()) {
            missing.add("GOOGLE_OAUTH_CLIENT_ID");
        }
        if (clientSecret.isBlank()) {
            missing.add("GOOGLE_OAUTH_CLIENT_SECRET");
        }
        return new OAuthConfigStatus(missing.isEmpty(), List.copyOf(missing), redirectUri, frontendRedirectBase);
    }

    public String buildAuthorizationUrl(Long userId, ConnectorProviderType provider) {
        if (!isGoogleProvider(provider)) {
            throw new ConnectorValidationException("OAuth authorization URL is only supported for Google providers");
        }
        OAuthConfigStatus status = getOAuthConfigurationStatus();
        if (!status.configured()) {
            throw new ConnectorValidationException(
                    "Google OAuth is not configured on this server (missing "
                            + String.join(", ", status.missingVariables()) + ")");
        }
        String state = signState(userId, provider, Instant.now().plusSeconds(600).getEpochSecond());
        String scopeParam = String.join(" ", leastPrivilegeScopes(provider));
        return GOOGLE_AUTH_ENDPOINT
                + "?client_id=" + urlEncode(clientId)
                + "&redirect_uri=" + urlEncode(redirectUri)
                + "&response_type=code"
                + "&scope=" + urlEncode(scopeParam)
                + "&access_type=offline"
                + "&prompt=consent"
                + "&include_granted_scopes=true"
                + "&state=" + urlEncode(state);
    }

    public String signState(Long userId, ConnectorProviderType provider, long expiresAtEpochSec) {
        byte[] nonceBytes = new byte[12];
        SECURE_RANDOM.nextBytes(nonceBytes);
        String nonce = HexFormat.of().formatHex(nonceBytes);
        String payload = userId + ":" + provider.name() + ":" + expiresAtEpochSec + ":" + nonce;
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String sig = computeHmac(encodedPayload);
        return encodedPayload + "." + sig;
    }

    public OAuthStatePayload verifyState(String state) {
        if (state == null || !state.contains(".")) {
            throw new ConnectorUnauthorizedException("Invalid OAuth state");
        }
        String[] parts = state.split("\\.", 2);
        String encodedPayload = parts[0];
        String providedSig = parts[1];
        String expectedSig = computeHmac(encodedPayload);
        if (!MessageDigest.isEqual(
                providedSig.getBytes(StandardCharsets.UTF_8),
                expectedSig.getBytes(StandardCharsets.UTF_8))) {
            throw new ConnectorUnauthorizedException("Invalid OAuth state signature");
        }
        String decoded;
        Long userId;
        ConnectorProviderType provider;
        long expiresAt;
        String nonce;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(encodedPayload), StandardCharsets.UTF_8);
            String[] fields = decoded.split(":", 4);
            if (fields.length != 4) {
                throw new ConnectorUnauthorizedException("Malformed OAuth state payload");
            }
            userId = Long.parseLong(fields[0]);
            provider = ConnectorProviderType.valueOf(fields[1]);
            expiresAt = Long.parseLong(fields[2]);
            nonce = fields[3];
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new ConnectorUnauthorizedException("Malformed OAuth state payload");
        }
        if (Instant.now().getEpochSecond() > expiresAt) {
            throw new ConnectorUnauthorizedException("OAuth state has expired");
        }
        return new OAuthStatePayload(userId, provider, expiresAt, nonce);
    }

    /**
     * Verifies signature, expiry, and consumes the nonce so a Google OAuth callback state cannot be replayed.
     * Uses atomic Redis SET NX EX when Redis is available for multi-instance replay protection (fail-closed on Redis error).
     */
    public OAuthStatePayload verifyAndConsumeState(String state) {
        OAuthStatePayload payload = verifyState(state);
        long now = Instant.now().getEpochSecond();
        if (redisTemplate != null) {
            long ttlSec = Math.max(1L, payload.expiresAtEpochSec() - now);
            String key = "orynx:oauth:state:nonce:google:" + sha256Hex(payload.nonce());
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(ttlSec));
                if (!Boolean.TRUE.equals(acquired)) {
                    throw new ConnectorUnauthorizedException("OAuth state has already been used");
                }
                return payload;
            } catch (ConnectorUnauthorizedException e) {
                throw e;
            } catch (Exception e) {
                log.error("Failed to check Google OAuth state nonce in Redis: {}", sanitizeError(e.getMessage()));
                throw new ConnectorUnauthorizedException("OAuth state replay protection unavailable");
            }
        }
        if (requireSharedReplayStore && redisTemplate == null) {
            throw new ConnectorUnauthorizedException("Shared OAuth state replay store is required in production/staging");
        }
        consumedNonces.entrySet().removeIf(e -> e.getValue() < now);
        if (consumedNonces.size() >= 10_000) {
            throw new ConnectorUnauthorizedException("Google OAuth state replay cache saturated");
        }
        if (consumedNonces.putIfAbsent(payload.nonce(), payload.expiresAtEpochSec()) != null) {
            throw new ConnectorUnauthorizedException("OAuth state has already been used");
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

    public OAuthTokenResult exchangeAuthorizationCode(String code, ConnectorProviderType provider) {
        if (code == null || code.isBlank()) {
            throw new ConnectorValidationException("Missing OAuth authorization code");
        }
        if (clientId.isBlank() || clientSecret.isBlank()) {
            throw new ConnectorValidationException("Google OAuth client credentials are not configured");
        }
        String form = "code=" + urlEncode(code)
                + "&client_id=" + urlEncode(clientId)
                + "&client_secret=" + urlEncode(clientSecret)
                + "&redirect_uri=" + urlEncode(redirectUri)
                + "&grant_type=authorization_code";

        Map<String, Object> tokenResp = postForm(GOOGLE_TOKEN_ENDPOINT, form);
        String accessToken = stringVal(tokenResp.get("access_token"));
        if (accessToken == null || accessToken.isBlank()) {
            throw new ConnectorUnauthorizedException("Google OAuth token exchange failed");
        }
        String refreshToken = stringVal(tokenResp.get("refresh_token"));
        long expiresIn = tokenResp.get("expires_in") instanceof Number n ? n.longValue() : 3600L;
        Instant expiresAt = Instant.now().plusSeconds(Math.max(60L, expiresIn));
        String scopeStr = stringVal(tokenResp.get("scope"));
        List<String> scopes = (scopeStr != null && !scopeStr.isBlank())
                ? Arrays.asList(scopeStr.trim().split("\\s+"))
                : leastPrivilegeScopes(provider);

        Map<String, Object> profile = fetchUserInfo(accessToken);
        String email = stringVal(profile.get("email"));
        String sub = stringVal(profile.get("id"));
        String externalAccountId = email != null && !email.isBlank() ? email : (sub != null ? sub : "google-account");

        return new OAuthTokenResult(accessToken, refreshToken, expiresAt, scopes, email, externalAccountId);
    }

    /**
     * Returns a valid access token for the connection, refreshing via Google OAuth if expiring within 5 minutes.
     */
    @Transactional
    public String getValidAccessToken(ConnectorConnection connection) {
        ConnectorConnection lockedConnection = connection;
        if (connection != null && connection.getId() != null) {
            lockedConnection = connectionRepository.findByIdForUpdate(connection.getId())
                    .orElse(connection);
        }
        return getValidAccessTokenLocked(lockedConnection);
    }

    private String getValidAccessTokenLocked(ConnectorConnection connection) {
        if (connection == null) {
            throw new ConnectorNotFoundException("Connector connection not found");
        }
        Map<String, Object> creds = credentialService.decryptCredentials(connection);
        String accessToken = stringVal(creds.get("accessToken"));
        String refreshToken = stringVal(creds.get("refreshToken"));
        Instant expiresAt = connection.getTokenExpiresAt();

        boolean needsRefresh = accessToken == null || accessToken.isBlank()
                || (expiresAt != null && expiresAt.isBefore(Instant.now().plusSeconds(300)));

        if (!needsRefresh) {
            return accessToken;
        }
        if (refreshToken == null || refreshToken.isBlank()) {
            connection.setStatus(ConnectorConnectionStatus.EXPIRED);
            connection.setLastError("OAuth access token expired and no refresh token is available");
            connectionRepository.save(connection);
            throw new ConnectorUnauthorizedException("OAuth access token expired; reconnect required");
        }

        return refreshAccessToken(connection, creds, refreshToken);
    }

    String refreshAccessToken(ConnectorConnection connection, Map<String, Object> creds, String refreshToken) {
        if (clientId.isBlank() || clientSecret.isBlank()) {
            throw new ConnectorValidationException("Google OAuth client credentials are not configured for refresh");
        }
        String form = "client_id=" + urlEncode(clientId)
                + "&client_secret=" + urlEncode(clientSecret)
                + "&refresh_token=" + urlEncode(refreshToken)
                + "&grant_type=refresh_token";
        try {
            Map<String, Object> resp = postForm(GOOGLE_TOKEN_ENDPOINT, form);
            String newAccessToken = stringVal(resp.get("access_token"));
            if (newAccessToken == null || newAccessToken.isBlank()) {
                throw new ConnectorUnauthorizedException("Token refresh response missing access_token");
            }
            long expiresIn = resp.get("expires_in") instanceof Number n ? n.longValue() : 3600L;
            Map<String, Object> updatedCreds = new LinkedHashMap<>(creds);
            updatedCreds.put("accessToken", newAccessToken);
            String newRefresh = stringVal(resp.get("refresh_token"));
            if (newRefresh != null && !newRefresh.isBlank()) {
                updatedCreds.put("refreshToken", newRefresh);
            }

            var encrypted = credentialService.encryptCredentials(updatedCreds);
            connection.setCredentialsCiphertext(encrypted.ciphertextBase64());
            connection.setCredentialsIv(encrypted.ivBase64());
            connection.setCredentialsKeyVersion(encrypted.keyVersion());
            connection.setTokenExpiresAt(Instant.now().plusSeconds(Math.max(60L, expiresIn)));
            connection.setLastRefreshedAt(Instant.now());
            connection.setStatus(ConnectorConnectionStatus.ACTIVE);
            connection.setLastError(null);
            connectionRepository.save(connection);
            return newAccessToken;
        } catch (Exception e) {
            String error = sanitizeError(e.getMessage());
            boolean invalidOrRevoked = e instanceof ConnectorUnauthorizedException
                    && error != null
                    && (error.contains("Google OAuth HTTP 400")
                    || error.contains("Google OAuth HTTP 401")
                    || error.contains("Google OAuth HTTP 403"));
            if (invalidOrRevoked) {
                connection.setStatus(ConnectorConnectionStatus.EXPIRED);
                connection.setLastError("Google OAuth refresh token is invalid or revoked");
            } else {
                connection.setStatus(ConnectorConnectionStatus.ACTIVE);
                connection.setLastError("Temporary token refresh failure: " + error);
            }
            connectionRepository.save(connection);
            throw new ConnectorUnauthorizedException("Failed to refresh Google OAuth token");
        }
    }

    public void revokeConnectionTokens(ConnectorConnection connection) {
        if (connection == null || !isGoogleProvider(connection.getProvider())) {
            return;
        }
        try {
            Map<String, Object> creds = credentialService.decryptCredentials(connection);
            String tokenToRevoke = stringVal(creds.get("refreshToken"));
            if (tokenToRevoke == null || tokenToRevoke.isBlank()) {
                tokenToRevoke = stringVal(creds.get("accessToken"));
            }
            if (tokenToRevoke != null && !tokenToRevoke.isBlank()) {
                postForm(GOOGLE_REVOKE_ENDPOINT, "token=" + urlEncode(tokenToRevoke));
            }
        } catch (Exception e) {
            log.warn("Best-effort Google OAuth token revocation failed for connection {}: {}",
                    connection.getId(), sanitizeError(e.getMessage()));
        }
    }

    public String getFrontendRedirectBase() {
        return frontendRedirectBase;
    }

    private Map<String, Object> fetchUserInfo(String accessToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(GOOGLE_USERINFO_ENDPOINT))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
            }
        } catch (Exception e) {
            log.debug("Google userinfo lookup skipped/failed: {}", sanitizeError(e.getMessage()));
        }
        return Collections.emptyMap();
    }

    private Map<String, Object> postForm(String url, String formBody) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ConnectorUnauthorizedException("Google OAuth HTTP " + response.statusCode());
            }
            if (response.body() == null || response.body().isBlank()) {
                return Collections.emptyMap();
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorUnauthorizedException("Google OAuth request failed: " + sanitizeError(e.getMessage()));
        }
    }

    private String computeHmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stateSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign OAuth state", e);
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String stringVal(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private static String sanitizeError(String msg) {
        if (msg == null) return "unknown";
        return msg.replaceAll("[\\r\\n]+", " ").substring(0, Math.min(msg.length(), 200));
    }
}
