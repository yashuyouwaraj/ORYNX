package com.orynx.orchestrator.secrets;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM implementation of SecretCipher with unique 96-bit random IV per encryption
 * and fail-closed validation when the master encryption key is missing or under-length.
 */
@Component
public class AesGcmSecretCipher implements SecretCipher {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final int REQUIRED_KEY_BYTES = 32;

    private final SecretKey masterKey;
    private final int keyVersion;
    private final SecureRandom secureRandom = new SecureRandom();

    public AesGcmSecretCipher(
            @Value("${orynx.secrets.master-key:}") String configuredMasterKey,
            @Value("${orynx.secrets.key-version:1}") int keyVersion
    ) {
        this.masterKey = parseMasterKey(configuredMasterKey);
        this.keyVersion = Math.max(1, keyVersion);
    }

    @Override
    public EncryptedPayload encrypt(String plaintext) {
        if (plaintext == null) {
            throw new IllegalArgumentException("Secret value must not be null");
        }
        SecretKey key = requireKey();
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedPayload(
                    Base64.getEncoder().encodeToString(ciphertext),
                    Base64.getEncoder().encodeToString(iv),
                    keyVersion
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt secret");
        }
    }

    @Override
    public String decrypt(String ciphertextBase64, String ivBase64, int keyVersion) {
        SecretKey key = requireKey();
        try {
            byte[] ciphertext = Base64.getDecoder().decode(ciphertextBase64);
            byte[] iv = Base64.getDecoder().decode(ivBase64);
            if (iv.length != IV_LENGTH_BYTES) {
                throw new IllegalStateException("Invalid IV length");
            }
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt secret");
        }
    }

    private SecretKey requireKey() {
        if (masterKey == null) {
            throw new SecretVaultConfigurationException(
                    "Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"
            );
        }
        return masterKey;
    }

    static SecretKey parseMasterKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            byte[] decoded = Base64.getDecoder().decode(trimmed);
            if (decoded.length == REQUIRED_KEY_BYTES) {
                return new SecretKeySpec(decoded, "AES");
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to raw UTF-8 byte length check
        }
        byte[] rawBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length == REQUIRED_KEY_BYTES) {
            return new SecretKeySpec(rawBytes, "AES");
        }
        return null;
    }
}
