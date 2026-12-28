package com.orynx.orchestrator.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GoogleOAuthServiceTest {

    @Mock
    private ConnectorCredentialService credentialService;

    @Mock
    private ConnectorConnectionRepository connectionRepository;

    private GoogleOAuthService newService(String clientId, String clientSecret) {
        return new GoogleOAuthService(
                clientId,
                clientSecret,
                "http://localhost:8080/api/v1/connectors/oauth/google/callback",
                "test-oauth-state-secret-key-32chars!",
                "http://localhost:3000/integrations",
                credentialService,
                connectionRepository
        );
    }

    @Test
    void reportsMissingClientIdAndSecretWithoutExposingSecrets() {
        GoogleOAuthService unconfigured = newService("", "");
        GoogleOAuthService.OAuthConfigStatus status = unconfigured.getOAuthConfigurationStatus();

        assertThat(status.configured()).isFalse();
        assertThat(status.missingVariables()).containsExactly("GOOGLE_OAUTH_CLIENT_ID", "GOOGLE_OAUTH_CLIENT_SECRET");
        assertThat(status.redirectUri()).isEqualTo("http://localhost:8080/api/v1/connectors/oauth/google/callback");

        assertThatThrownBy(() -> unconfigured.buildAuthorizationUrl(42L, ConnectorProviderType.GMAIL))
                .isInstanceOf(ConnectorValidationException.class)
                .hasMessageContaining("GOOGLE_OAUTH_CLIENT_ID")
                .hasMessageContaining("GOOGLE_OAUTH_CLIENT_SECRET");
    }

    @Test
    void buildsAuthorizationUrlsWithLeastPrivilegeScopesForAllGoogleProviders() {
        GoogleOAuthService configured = newService("test-client-id.apps.googleusercontent.com", "test-client-secret");
        GoogleOAuthService.OAuthConfigStatus status = configured.getOAuthConfigurationStatus();
        assertThat(status.configured()).isTrue();
        assertThat(status.missingVariables()).isEmpty();

        for (ConnectorProviderType provider : List.of(
                ConnectorProviderType.GMAIL,
                ConnectorProviderType.GOOGLE_SHEETS,
                ConnectorProviderType.GOOGLE_DRIVE)) {
            String url = configured.buildAuthorizationUrl(77L, provider);
            assertThat(url).startsWith("https://accounts.google.com/o/oauth2/v2/auth?");
            assertThat(url).contains("client_id=test-client-id.apps.googleusercontent.com");
            assertThat(url).contains("access_type=offline");
            assertThat(url).contains("prompt=consent");
            assertThat(url).contains("state=");
            if (provider == ConnectorProviderType.GMAIL) {
                assertThat(url).contains("gmail.readonly");
            } else if (provider == ConnectorProviderType.GOOGLE_SHEETS) {
                assertThat(url).contains("spreadsheets");
            } else {
                assertThat(url).contains("drive.file");
            }
        }
    }

    @Test
    void verifiesSignedStateAndRejectsTamperedOrExpiredState() {
        GoogleOAuthService service = newService("client-id", "client-secret");
        String validState = service.signState(19L, ConnectorProviderType.GOOGLE_DRIVE, Instant.now().plusSeconds(300).getEpochSecond());

        GoogleOAuthService.OAuthStatePayload payload = service.verifyState(validState);
        assertThat(payload.userId()).isEqualTo(19L);
        assertThat(payload.provider()).isEqualTo(ConnectorProviderType.GOOGLE_DRIVE);

        assertThatThrownBy(() -> service.verifyState(validState + "tampered"))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        String expiredState = service.signState(19L, ConnectorProviderType.GMAIL, Instant.now().minusSeconds(10).getEpochSecond());
        assertThatThrownBy(() -> service.verifyState(expiredState))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        // Single-use nonce replay protection
        assertThat(service.verifyAndConsumeState(validState).userId()).isEqualTo(19L);
        assertThatThrownBy(() -> service.verifyAndConsumeState(validState))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("already been used");

        assertThatThrownBy(() -> service.verifyState("!!!not-base64!!!.deadbeef"))
                .isInstanceOf(ConnectorUnauthorizedException.class);
    }

    @Test
    void refreshesExpiredAccessTokenAndUpdatesEncryptedCredentials() {
        GoogleOAuthService service = newService("client-id", "client-secret");
        ConnectorConnection connection = ConnectorConnection.builder()
                .id(31L)
                .provider(ConnectorProviderType.GOOGLE_SHEETS)
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();
        Map<String, Object> credentials = Map.of(
                "accessToken", "old-access",
                "refreshToken", "refresh-token");

        service.setHttpExecutor(request -> mockJsonResponse(200,
                "{\"access_token\":\"new-access\",\"expires_in\":3600}"));
        when(credentialService.encryptCredentials(any()))
                .thenReturn(new com.orynx.orchestrator.secrets.SecretCipher.EncryptedPayload(
                        "cipher", "iv", 1));

        String accessToken = service.refreshAccessToken(connection, credentials, "refresh-token");

        assertThat(accessToken).isEqualTo("new-access");
        assertThat(connection.getStatus()).isEqualTo(ConnectorConnectionStatus.ACTIVE);
        assertThat(connection.getCredentialsCiphertext()).isEqualTo("cipher");
        assertThat(connection.getLastError()).isNull();
    }

    @Test
    void marksRefreshTokenExpiredOnlyForRevokedOrInvalidOAuthResponses() {
        GoogleOAuthService revoked = newService("client-id", "client-secret");
        revoked.setHttpExecutor(request -> mockJsonResponse(401,
                "{\"error\":\"invalid_grant\"}"));
        ConnectorConnection revokedConnection = ConnectorConnection.builder()
                .id(32L)
                .provider(ConnectorProviderType.GOOGLE_DRIVE)
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();
        Map<String, Object> credentials = Map.of(
                "accessToken", "old-access",
                "refreshToken", "revoked-refresh");

        assertThatThrownBy(() -> revoked.refreshAccessToken(
                revokedConnection, credentials, "revoked-refresh"))
                .isInstanceOf(ConnectorUnauthorizedException.class);
        assertThat(revokedConnection.getStatus()).isEqualTo(ConnectorConnectionStatus.EXPIRED);
        assertThat(revokedConnection.getLastError()).contains("invalid or revoked");

        GoogleOAuthService rateLimited = newService("client-id", "client-secret");
        rateLimited.setHttpExecutor(request -> mockJsonResponse(429,
                "{\"error\":\"rate_limit_exceeded\"}"));
        ConnectorConnection rateLimitedConnection = ConnectorConnection.builder()
                .id(33L)
                .provider(ConnectorProviderType.GMAIL)
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();

        assertThatThrownBy(() -> rateLimited.refreshAccessToken(
                rateLimitedConnection, credentials, "refresh-token"))
                .isInstanceOf(ConnectorUnauthorizedException.class);
        assertThat(rateLimitedConnection.getStatus()).isEqualTo(ConnectorConnectionStatus.ACTIVE);
        assertThat(rateLimitedConnection.getLastError()).contains("Temporary token refresh failure");
    }

    @Test
    void verifyAndConsumeState_usesRedisAtomicallyAndFailsClosedOnRedisError() {
        GoogleOAuthService service = newService("client-id", "client-secret");
        org.springframework.data.redis.core.StringRedisTemplate redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        service.setRedisTemplate(redis);

        String state = service.signState(19L, ConnectorProviderType.GMAIL, Instant.now().plusSeconds(300).getEpochSecond());

        when(ops.setIfAbsent(org.mockito.ArgumentMatchers.startsWith("orynx:oauth:state:nonce:google:"), org.mockito.ArgumentMatchers.eq("1"), any(java.time.Duration.class)))
                .thenReturn(Boolean.TRUE)
                .thenReturn(Boolean.FALSE)
                .thenThrow(new RuntimeException("redis unavailable"));

        assertThat(service.verifyAndConsumeState(state).userId()).isEqualTo(19L);
        assertThatThrownBy(() -> service.verifyAndConsumeState(state))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("already been used");
        assertThatThrownBy(() -> service.verifyAndConsumeState(state))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("unavailable");
    }

    @Test
    void verifyAndConsumeState_requiresSharedReplayStoreInProductionStagingOrDocker() {
        for (String profile : List.of("production", "staging", "docker")) {
            GoogleOAuthService service = newService("client-id", "client-secret");
            service.setReplayStoreConfig(false, profile);
            String state = service.signState(19L, ConnectorProviderType.GMAIL, Instant.now().plusSeconds(300).getEpochSecond());
            assertThatThrownBy(() -> service.verifyAndConsumeState(state))
                    .isInstanceOf(ConnectorUnauthorizedException.class)
                    .hasMessageContaining("Shared OAuth state replay store is required");
        }
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockJsonResponse(int status, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        if (status >= 200 && status < 300) {
            when(response.body()).thenReturn(body);
        }
        return response;
    }
}
