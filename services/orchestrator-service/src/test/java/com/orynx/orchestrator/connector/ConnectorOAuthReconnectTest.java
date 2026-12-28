package com.orynx.orchestrator.connector;

import com.orynx.orchestrator.secrets.SecretCipher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConnectorOAuthReconnectTest {

    @Test
    void reconnectPreservesExistingRefreshTokenWhenGoogleOmitsIt() {
        ConnectorConnectionRepository connectionRepository = mock(ConnectorConnectionRepository.class);
        ConnectorSubscriptionRepository subscriptionRepository = mock(ConnectorSubscriptionRepository.class);
        ConnectorDeliveryRepository deliveryRepository = mock(ConnectorDeliveryRepository.class);
        WorkflowRepository workflowRepository = mock(WorkflowRepository.class);
        ConnectorCredentialService credentialService = mock(ConnectorCredentialService.class);
        GoogleOAuthService googleOAuthService = mock(GoogleOAuthService.class);
        ConnectorDeliveryDispatcher deliveryDispatcher = mock(ConnectorDeliveryDispatcher.class);

        ConnectorConnection existing = ConnectorConnection.builder()
                .id(20L)
                .userId(42L)
                .provider(ConnectorProviderType.GOOGLE_SHEETS)
                .externalAccountId("user@example.com")
                .authType(ConnectorAuthType.OAUTH2)
                .build();

        when(googleOAuthService.verifyAndConsumeState("state"))
                .thenReturn(new GoogleOAuthService.OAuthStatePayload(
                        42L, ConnectorProviderType.GOOGLE_SHEETS, Instant.now().plusSeconds(300).getEpochSecond(), "nonce"));
        when(googleOAuthService.exchangeAuthorizationCode("code", ConnectorProviderType.GOOGLE_SHEETS))
                .thenReturn(new GoogleOAuthService.OAuthTokenResult(
                        "new-access-token", null, Instant.now().plusSeconds(3600),
                        List.of("https://www.googleapis.com/auth/spreadsheets"), "user@example.com", "user@example.com"));
        when(connectionRepository.findByUserIdAndProviderAndExternalAccountId(
                42L, ConnectorProviderType.GOOGLE_SHEETS, "user@example.com"))
                .thenReturn(Optional.of(existing));
        when(credentialService.decryptCredentials(existing))
                .thenReturn(Map.of("accessToken", "old-access-token", "refreshToken", "existing-refresh-token"));
        when(credentialService.encryptCredentials(any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> credentials = (Map<String, Object>) invocation.getArgument(0);
                    assertThat(credentials)
                            .containsEntry("accessToken", "new-access-token")
                            .containsEntry("refreshToken", "existing-refresh-token");
                    return new SecretCipher.EncryptedPayload("ciphertext", "iv", 1);
                });
        when(connectionRepository.save(existing)).thenReturn(existing);

        ConnectorService service = new ConnectorService(
                connectionRepository,
                subscriptionRepository,
                deliveryRepository,
                workflowRepository,
                credentialService,
                googleOAuthService,
                deliveryDispatcher,
                List.of());

        ConnectorDtos.ConnectionResponse response = service.completeGoogleOAuthCallback("code", "state");

        assertThat(response.status()).isEqualTo(ConnectorConnectionStatus.ACTIVE);
        verify(connectionRepository).save(existing);
    }
}
