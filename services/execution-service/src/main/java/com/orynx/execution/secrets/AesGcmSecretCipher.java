package com.orynx.execution.secrets;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Component
public class AesGcmSecretCipher implements SecretCipher {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final int REQUIRED_KEY_BYTES = 32;

    private final SecretKey masterKey;

    public AesGcmSecretCipher(@Value("${orynx.secrets.master-key:}") String configuredMasterKey) {
        this.masterKey = parseMasterKey(configuredMasterKey);
    }

    @Override
    public String decrypt(String ciphertextBase64, String ivBase64, int keyVersion) {
        if (masterKey == null) {
            throw new IllegalStateException(
                    "Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"
            );
        }
        try {
            byte[] ciphertext = Base64.getDecoder().decode(ciphertextBase64);
            byte[] iv = Base64.getDecoder().decode(ivBase64);
            if (iv.length != IV_LENGTH_BYTES) {
                throw new IllegalStateException("Invalid IV length");
            }
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt secret");
        }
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
            // Fall through to UTF-8 raw byte length check
        }
        byte[] rawBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length == REQUIRED_KEY_BYTES) {
            return new SecretKeySpec(rawBytes, "AES");
        }
        return null;
    }
}
