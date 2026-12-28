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

    @Test
    void multiKeyRingEncryptsWithActiveKeyDecryptsHistoricalAndRejectsInvalidOrUnknownKeys() {
        String keyV1 = randomMasterKeyBase64();
        String keyV2 = randomMasterKeyBase64();

        AesGcmSecretCipher v1Cipher = new AesGcmSecretCipher(keyV1, 1);
        SecretCipher.EncryptedPayload v1Payload = v1Cipher.encrypt("synthetic-old-secret");
        assertThat(v1Payload.keyVersion()).isEqualTo(1);

        AesGcmSecretCipher rotated = new AesGcmSecretCipher("", 2, "1:" + keyV1 + ",2:" + keyV2);
        assertThat(rotated.getActiveKeyVersion()).isEqualTo(2);
        assertThat(rotated.decrypt(v1Payload.ciphertextBase64(), v1Payload.ivBase64(), 1))
                .isEqualTo("synthetic-old-secret");

        SecretCipher.EncryptedPayload v2Payload = rotated.encrypt("synthetic-new-secret");
        assertThat(v2Payload.keyVersion()).isEqualTo(2);
        assertThat(rotated.decrypt(v2Payload.ciphertextBase64(), v2Payload.ivBase64(), 2))
                .isEqualTo("synthetic-new-secret");

        // Unknown key version never falls back to active key
        assertThatThrownBy(() -> rotated.decrypt(v1Payload.ciphertextBase64(), v1Payload.ivBase64(), 99))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown or unavailable");

        // Tampered IV fails authentication
        byte[] ivBytes = Base64.getDecoder().decode(v2Payload.ivBase64());
        ivBytes[0] ^= 0x55;
        String tamperedIv = Base64.getEncoder().encodeToString(ivBytes);
        assertThatThrownBy(() -> rotated.decrypt(v2Payload.ciphertextBase64(), tamperedIv, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to decrypt secret");

        // Invalid/conflicting/duplicate key rings fail fast
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 1, "1:not-a-valid-key"))
                .isInstanceOf(SecretVaultConfigurationException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 1, "1:" + keyV1 + ",1:" + keyV2))
                .isInstanceOf(SecretVaultConfigurationException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 3, "1:" + keyV1 + ",2:" + keyV2))
                .isInstanceOf(SecretVaultConfigurationException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher(keyV2, 1, "1:" + keyV1))
                .isInstanceOf(SecretVaultConfigurationException.class);
    }

    @Test
    void lifecycleEnforcesExpiryRevocationIdempotencyOrgAuthAndAuditing() {
        UserSecretRepository repo = mock(UserSecretRepository.class);
        com.orynx.orchestrator.enterprise.persistence.EnterpriseMembershipRepository memberRepo =
                mock(com.orynx.orchestrator.enterprise.persistence.EnterpriseMembershipRepository.class);
        com.orynx.orchestrator.enterprise.persistence.EnterpriseAuditEventRepository auditRepo =
                mock(com.orynx.orchestrator.enterprise.persistence.EnterpriseAuditEventRepository.class);

        AesGcmSecretCipher cipher = new AesGcmSecretCipher(randomMasterKeyBase64(), 1);
        SecretService service = new SecretService(repo, cipher);
        service.setEnterpriseMembershipRepository(memberRepo);
        service.setEnterpriseAuditEventRepository(auditRepo);
        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        service.setClock(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));

        // Past or equal expiry rejected
        assertThatThrownBy(() -> service.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("EXP_KEY").value("val").expiresAt(now).build(), 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("future UTC");

        // Unauthorized org rejected and audited
        when(memberRepo.findByOrgRefIdAndUserId(50L, 1L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("ORG_KEY").value("val").orgId(50L).build(), 1L))
                .isInstanceOf(SecretAccessDeniedException.class);
        verify(auditRepo).save(argThat(ev ->
                ev.getOrgRefId().equals(50L) && "DENY".equals(ev.getOutcome()) && "USER_SECRET".equals(ev.getResourceType())));

        // Authorized ACTIVE member can create org-scoped secret with future expiry
        when(memberRepo.findByOrgRefIdAndUserId(50L, 1L)).thenReturn(Optional.of(
                com.orynx.orchestrator.enterprise.persistence.EnterpriseMembershipEntity.builder()
                        .orgRefId(50L).userId(1L)
                        .status(com.orynx.orchestrator.enterprise.EnterpriseDtos.MembershipStatus.ACTIVE)
                        .build()
        ));
        when(repo.findByUserIdAndSecretKey(1L, "ORG_KEY")).thenReturn(Optional.empty());
        when(repo.save(any(UserSecret.class))).thenAnswer(inv -> {
            UserSecret s = inv.getArgument(0);
            if (s.getId() == null) s.setId(99L);
            return s;
        });

        SecretMetadataResponse created = service.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("ORG_KEY").value("synthetic-org-val")
                        .orgId(50L).expiresAt(now.plusSeconds(60)).build(), 1L);
        assertThat(created.isActive()).isTrue();
        assertThat(created.getOrgId()).isEqualTo(50L);
        assertThat(created.getExpiresAt()).isEqualTo(now.plusSeconds(60));

        // Revocation is persistent and idempotent
        UserSecret stored = UserSecret.builder()
                .id(99L).userId(1L).orgId(50L).secretKey("ORG_KEY")
                .encryptedValue("enc").iv("iv").keyVersion(1)
                .expiresAt(now.plusSeconds(60)).createdAt(now).updatedAt(now).build();
        when(repo.findByIdAndUserId(99L, 1L)).thenReturn(Optional.of(stored));
        when(repo.findByUserIdAndSecretKey(1L, "ORG_KEY")).thenReturn(Optional.of(stored));

        assertThat(service.existsForUser(1L, "ORG_KEY")).isTrue();
        SecretMetadataResponse rev1 = service.revokeSecret(99L, 1L);
        assertThat(rev1.isActive()).isFalse();
        assertThat(rev1.getRevokedAt()).isEqualTo(now);
        assertThat(service.existsForUser(1L, "ORG_KEY")).isFalse();

        // Repeated revoke is idempotent (preserves original revokedAt and does not re-save)
        reset(repo);
        when(repo.findByIdAndUserId(99L, 1L)).thenReturn(Optional.of(stored));
        SecretMetadataResponse rev2 = service.revokeSecret(99L, 1L);
        assertThat(rev2.getRevokedAt()).isEqualTo(now);
        verify(repo, never()).save(any());

        // Cross-user revoke fails identically as not found
        when(repo.findByIdAndUserId(99L, 2L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.revokeSecret(99L, 2L))
                .isInstanceOf(SecretNotFoundException.class);
    }
}
