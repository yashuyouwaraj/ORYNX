package com.orynx.orchestrator.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
                assertThat(url).contains("spreadsheets.readonly");
            } else {
                assertThat(url).contains("drive.readonly");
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
    }
}
