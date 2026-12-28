package com.orynx.orchestrator.secrets;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Version-aware AES-256-GCM implementation of SecretCipher.
 * Supports an active encryption key version plus historical decryption keys configured via
 * {@code orynx.secrets.key-ring} (format: {@code "1:<key>,2:<key>"}) while remaining
 * backward compatible with single-key {@code orynx.secrets.master-key}.
 * Fails closed on unknown key versions, invalid key entries, or authentication failures.
 */
@Component
public class AesGcmSecretCipher implements SecretCipher {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final int REQUIRED_KEY_BYTES = 32;

    private final Map<Integer, SecretKey> keyRing;
    private final int activeKeyVersion;
    private final SecureRandom secureRandom = new SecureRandom();

    public AesGcmSecretCipher(String configuredMasterKey, int keyVersion) {
        this(configuredMasterKey, keyVersion, "");
    }

    @Autowired
    public AesGcmSecretCipher(
            @Value("${orynx.secrets.master-key:}") String configuredMasterKey,
            @Value("${orynx.secrets.key-version:1}") int keyVersion,
            @Value("${orynx.secrets.key-ring:}") String configuredKeyRing
    ) {
        if (keyVersion < 1) {
            throw new SecretVaultConfigurationException("orynx.secrets.key-version must be >= 1");
        }
        this.activeKeyVersion = keyVersion;
        Map<Integer, SecretKey> ring = new LinkedHashMap<>();

        if (configuredKeyRing != null && !configuredKeyRing.isBlank()) {
            parseKeyRingInto(configuredKeyRing, ring);
        }

        if (configuredMasterKey != null && !configuredMasterKey.isBlank()) {
            SecretKey legacyKey = parseMasterKey(configuredMasterKey);
            if (legacyKey != null) {
                SecretKey existing = ring.get(keyVersion);
                if (existing != null && !MessageDigest.isEqual(existing.getEncoded(), legacyKey.getEncoded())) {
                    throw new SecretVaultConfigurationException(
                            "Conflicting key material configured for secret key version " + keyVersion
                    );
                }
                ring.putIfAbsent(keyVersion, legacyKey);
            } else if (configuredKeyRing != null && !configuredKeyRing.isBlank()) {
                throw new SecretVaultConfigurationException(
                        "Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"
                );
            }
        }

        if (configuredKeyRing != null && !configuredKeyRing.isBlank() && !ring.containsKey(keyVersion)) {
            throw new SecretVaultConfigurationException(
                    "Active secret key version " + keyVersion + " is not present in ORYNX_SECRETS_KEY_RING"
            );
        }

        this.keyRing = Collections.unmodifiableMap(ring);
    }

    @Override
    public EncryptedPayload encrypt(String plaintext) {
        if (plaintext == null) {
            throw new IllegalArgumentException("Secret value must not be null");
        }
        SecretKey key = requireActiveKey();
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedPayload(
                    Base64.getEncoder().encodeToString(ciphertext),
                    Base64.getEncoder().encodeToString(iv),
                    activeKeyVersion
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt secret");
        }
    }

    @Override
    public String decrypt(String ciphertextBase64, String ivBase64, int keyVersion) {
        SecretKey key = requireKeyForVersion(keyVersion);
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

    public int getActiveKeyVersion() {
        return activeKeyVersion;
    }

    public boolean hasKeyVersion(int keyVersion) {
        return keyRing.containsKey(keyVersion);
    }

    private SecretKey requireActiveKey() {
        if (keyRing.isEmpty()) {
            throw new SecretVaultConfigurationException(
                    "Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"
            );
        }
        SecretKey key = keyRing.get(activeKeyVersion);
        if (key == null) {
            throw new SecretVaultConfigurationException(
                    "Active secret key version " + activeKeyVersion + " is not configured"
            );
        }
        return key;
    }

    private SecretKey requireKeyForVersion(int keyVersion) {
        if (keyRing.isEmpty()) {
            throw new SecretVaultConfigurationException(
                    "Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"
            );
        }
        if (keyVersion < 1) {
            throw new IllegalStateException("Invalid secret key version");
        }
        SecretKey key = keyRing.get(keyVersion);
        if (key == null) {
            throw new IllegalStateException("Unknown or unavailable secret key version");
        }
        return key;
    }

    private static void parseKeyRingInto(String configuredKeyRing, Map<Integer, SecretKey> target) {
        for (String rawEntry : configuredKeyRing.split(",", -1)) {
            String entry = rawEntry.trim();
            if (entry.isEmpty()) {
                throw new SecretVaultConfigurationException("Empty entry in ORYNX_SECRETS_KEY_RING");
            }
            int colon = entry.indexOf(':');
            if (colon <= 0 || colon == entry.length() - 1 || entry.indexOf(':', colon + 1) >= 0) {
                throw new SecretVaultConfigurationException("Malformed entry in ORYNX_SECRETS_KEY_RING; expected version:key");
            }
            String versionText = entry.substring(0, colon).trim();
            int version;
            try {
                version = Integer.parseInt(versionText);
            } catch (NumberFormatException nfe) {
                throw new SecretVaultConfigurationException("Invalid key version in ORYNX_SECRETS_KEY_RING");
            }
            if (version < 1) {
                throw new SecretVaultConfigurationException("Key version in ORYNX_SECRETS_KEY_RING must be >= 1");
            }
            if (target.containsKey(version)) {
                throw new SecretVaultConfigurationException("Duplicate key version in ORYNX_SECRETS_KEY_RING: " + version);
            }
            SecretKey parsedKey = parseMasterKey(entry.substring(colon + 1));
            if (parsedKey == null) {
                throw new SecretVaultConfigurationException(
                        "Invalid 256-bit key material in ORYNX_SECRETS_KEY_RING for version " + version
                );
            }
            target.put(version, parsedKey);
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
            // Fall through to raw UTF-8 byte length check
        }
        byte[] rawBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length == REQUIRED_KEY_BYTES) {
            return new SecretKeySpec(rawBytes, "AES");
        }
        return null;
    }
}
