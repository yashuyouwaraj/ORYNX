package com.orynx.orchestrator.secrets;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SecretVaultTest {

    private static String randomMasterKeyBase64() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @Test
    void aesGcmEncryptsDecryptsWithUniqueRandomIvAndRejectsTampering() {
        AesGcmSecretCipher cipher = new AesGcmSecretCipher(randomMasterKeyBase64(), 2);

        SecretCipher.EncryptedPayload p1 = cipher.encrypt("super-secret-api-token-123");
        SecretCipher.EncryptedPayload p2 = cipher.encrypt("super-secret-api-token-123");

        assertThat(p1.keyVersion()).isEqualTo(2);
        assertThat(p1.ivBase64()).isNotEqualTo(p2.ivBase64());
        assertThat(p1.ciphertextBase64()).isNotEqualTo(p2.ciphertextBase64());
        assertThat(p1.ciphertextBase64()).doesNotContain("super-secret-api-token-123");

        assertThat(cipher.decrypt(p1.ciphertextBase64(), p1.ivBase64(), 2)).isEqualTo("super-secret-api-token-123");
        assertThat(cipher.decrypt(p2.ciphertextBase64(), p2.ivBase64(), 2)).isEqualTo("super-secret-api-token-123");

        // Tampered ciphertext must fail closed without leaking plaintext
        byte[] raw = Base64.getDecoder().decode(p1.ciphertextBase64());
        raw[0] ^= 0xFF;
        String tampered = Base64.getEncoder().encodeToString(raw);
        assertThatThrownBy(() -> cipher.decrypt(tampered, p1.ivBase64(), 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to decrypt secret");
    }

    @Test
    void missingOrWeakMasterKeyFailsClosed() {
        AesGcmSecretCipher missing = new AesGcmSecretCipher("", 1);
        assertThatThrownBy(() -> missing.encrypt("token"))
                .isInstanceOf(SecretVaultConfigurationException.class)
                .hasMessageContaining("ORYNX_SECRETS_MASTER_KEY");

        AesGcmSecretCipher weak = new AesGcmSecretCipher("too-short-key", 1);
        assertThatThrownBy(() -> weak.encrypt("token"))
                .isInstanceOf(SecretVaultConfigurationException.class)
                .hasMessageContaining("ORYNX_SECRETS_MASTER_KEY");
    }

    @Test
    void secretServiceEnforcesUserOwnershipIsolationAndReturnsMetadataOnly() throws Exception {
        UserSecretRepository repo = mock(UserSecretRepository.class);
        AesGcmSecretCipher cipher = new AesGcmSecretCipher(randomMasterKeyBase64(), 1);
        SecretService service = new SecretService(repo, cipher);

        when(repo.findByUserIdAndSecretKey(1L, "STRIPE_KEY")).thenReturn(Optional.empty());
        when(repo.save(any(UserSecret.class))).thenAnswer(inv -> {
            UserSecret s = inv.getArgument(0);
            s.setId(42L);
            return s;
        });

        SecretMetadataResponse created = service.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("STRIPE_KEY").value("sk_live_very_secret_value").build(),
                1L
        );

        String serialized = new ObjectMapper().findAndRegisterModules().writeValueAsString(created);
        assertThat(created.getId()).isEqualTo(42L);
        assertThat(created.getSecretKey()).isEqualTo("STRIPE_KEY");
        assertThat(serialized).doesNotContain("sk_live_very_secret_value");

        // User 2 cannot delete User 1's secret
        when(repo.findByIdAndUserId(42L, 2L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.deleteSecret(42L, 2L))
                .isInstanceOf(SecretNotFoundException.class)
                .hasMessageContaining("Secret not found");
        verify(repo, never()).delete(any());

        // User 1 can delete User 1's secret
        UserSecret owned = UserSecret.builder()
                .id(42L).userId(1L).secretKey("STRIPE_KEY")
                .encryptedValue("enc").iv("iv").keyVersion(1)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build();
        when(repo.findByIdAndUserId(42L, 1L)).thenReturn(Optional.of(owned));
        service.deleteSecret(42L, 1L);
        verify(repo).delete(owned);

        // User 2 list only sees User 2's secrets
        when(repo.findByUserIdOrderBySecretKeyAsc(2L)).thenReturn(List.of());
        assertThat(service.listSecrets(2L)).isEmpty();
    }
}
