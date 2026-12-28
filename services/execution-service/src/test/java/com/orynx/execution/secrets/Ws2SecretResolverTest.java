package com.orynx.execution.secrets;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ws2SecretResolverTest {

    private static String randomKeyB64() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String[] encryptSynthetic(String keyB64, String plaintext) throws Exception {
        byte[] keyBytes = Base64.getDecoder().decode(keyB64);
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return new String[]{
                Base64.getEncoder().encodeToString(ct),
                Base64.getEncoder().encodeToString(iv)
        };
    }

    @Test
    void decryptsCurrentAndHistoricalKeysAndRejectsUnknownOrInvalidConfig() throws Exception {
        String key1 = randomKeyB64();
        String key2 = randomKeyB64();
        String[] encV1 = encryptSynthetic(key1, "synthetic-v1-token");
        String[] encV2 = encryptSynthetic(key2, "synthetic-v2-token");

        AesGcmSecretCipher ringCipher = new AesGcmSecretCipher("", 2, "1:" + key1 + ",2:" + key2);
        assertThat(ringCipher.getActiveKeyVersion()).isEqualTo(2);
        assertThat(ringCipher.hasKeyVersion(1)).isTrue();
        assertThat(ringCipher.hasKeyVersion(2)).isTrue();
        assertThat(ringCipher.decrypt(encV1[0], encV1[1], 1)).isEqualTo("synthetic-v1-token");
        assertThat(ringCipher.decrypt(encV2[0], encV2[1], 2)).isEqualTo("synthetic-v2-token");

        // Unknown key version fails closed with no fallback to another key
        assertThatThrownBy(() -> ringCipher.decrypt(encV1[0], encV1[1], 99))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown or unavailable");

        // Wrong key version cannot decrypt ciphertext encrypted under another key
        assertThatThrownBy(() -> ringCipher.decrypt(encV1[0], encV1[1], 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to decrypt secret");

        // Tampered IV fails closed
        byte[] badIv = Base64.getDecoder().decode(encV2[1]);
        badIv[0] ^= 0x01;
        String badIvB64 = Base64.getEncoder().encodeToString(badIv);
        assertThatThrownBy(() -> ringCipher.decrypt(encV2[0], badIvB64, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to decrypt secret");

        // Invalid key ring entries fail fast
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 1, "1:short"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 1, "1:" + key1 + ",1:" + key2))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher("", 3, "1:" + key1 + ",2:" + key2))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AesGcmSecretCipher(key2, 1, "1:" + key1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void enforcesUtcExpiryBoundaryRevocationAndOwnerIsolation() throws Exception {
        String key1 = randomKeyB64();
        String key2 = randomKeyB64();
        String secretVal = "synthetic-runtime-secret-xyz";
        String[] enc = encryptSynthetic(key1, secretVal);

        ExecutionUserSecretRepository repo = mock(ExecutionUserSecretRepository.class);
        AesGcmSecretCipher cipher = new AesGcmSecretCipher("", 2, "1:" + key1 + ",2:" + key2);
        DatabaseSecretResolver resolver = new DatabaseSecretResolver(repo, cipher);
        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        resolver.setClock(Clock.fixed(now, ZoneOffset.UTC));

        // Active secret with future expiry resolves via historical key v1
        ExecutionUserSecret active = ExecutionUserSecret.builder()
                .id(1L).userId(7L).secretKey("API_KEY")
                .encryptedValue(enc[0]).iv(enc[1]).keyVersion(1)
                .expiresAt(now.plusSeconds(1)).build();
        when(repo.findByUserIdAndSecretKey(7L, "API_KEY")).thenReturn(Optional.of(active));
        assertThat(resolver.resolve(7L, "API_KEY")).contains(secretVal);

        // Exact boundary (expiresAt == now) is expired -> fail closed
        active.setExpiresAt(now);
        assertThat(resolver.resolve(7L, "API_KEY")).isEmpty();

        // Past expiry -> fail closed
        active.setExpiresAt(now.minusSeconds(10));
        assertThat(resolver.resolve(7L, "API_KEY")).isEmpty();

        // Revoked secret -> fail closed even with future expiry
        active.setExpiresAt(now.plusSeconds(3600));
        active.setRevokedAt(now.minusSeconds(1));
        assertThat(resolver.resolve(7L, "API_KEY")).isEmpty();

        // Cross-user access fails closed (even if secret has org_id set)
        active.setOrgId(99L);
        active.setRevokedAt(null);
        when(repo.findByUserIdAndSecretKey(8L, "API_KEY")).thenReturn(Optional.empty());
        assertThat(resolver.resolve(8L, "API_KEY")).isEmpty();

        // Unknown key version fails closed without leaking secret value
        active.setKeyVersion(77);
        assertThatThrownBy(() -> resolver.resolve(7L, "API_KEY"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(secretVal);
    }
}
