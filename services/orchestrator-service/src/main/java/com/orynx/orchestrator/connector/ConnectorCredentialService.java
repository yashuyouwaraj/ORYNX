package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.secrets.SecretCipher;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;

/**
 * Encrypts and decrypts connector credentials and subscription signing secrets
 * using the orchestrator's authoritative SecretCipher (AES-256-GCM).
 */
@Service
@RequiredArgsConstructor
public class ConnectorCredentialService {

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final SecretCipher secretCipher;

    public SecretCipher.EncryptedPayload encryptCredentials(Map<String, Object> credentials) {
        try {
            String json = JSON_MAPPER.writeValueAsString(credentials != null ? credentials : Collections.emptyMap());
            return secretCipher.encrypt(json);
        } catch (Exception e) {
            throw new ConnectorValidationException("Failed to serialize connector credentials");
        }
    }

    public Map<String, Object> decryptCredentials(ConnectorConnection connection) {
        if (connection == null || connection.getCredentialsCiphertext() == null) {
            return Collections.emptyMap();
        }
        try {
            String json = secretCipher.decrypt(
                    connection.getCredentialsCiphertext(),
                    connection.getCredentialsIv(),
                    connection.getCredentialsKeyVersion()
            );
            return JSON_MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            throw new ConnectorUnauthorizedException("Unable to decrypt connector credentials");
        }
    }

    public SecretCipher.EncryptedPayload encryptSecret(String plaintextSecret) {
        if (plaintextSecret == null || plaintextSecret.isBlank()) {
            throw new ConnectorValidationException("Signing secret must not be blank");
        }
        return secretCipher.encrypt(plaintextSecret);
    }

    public String decryptSigningSecret(ConnectorSubscription subscription) {
        if (subscription == null
                || subscription.getSigningSecretCiphertext() == null
                || subscription.getSigningSecretIv() == null
                || subscription.getSigningSecretKeyVersion() == null) {
            throw new ConnectorUnauthorizedException("Subscription signing secret is not configured");
        }
        return secretCipher.decrypt(
                subscription.getSigningSecretCiphertext(),
                subscription.getSigningSecretIv(),
                subscription.getSigningSecretKeyVersion()
        );
    }

    public String generateSigningSecretHex() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public String generateSubscriptionKey() {
        byte[] bytes = new byte[16];
        SECURE_RANDOM.nextBytes(bytes);
        return "conn_" + HexFormat.of().formatHex(bytes);
    }
}
