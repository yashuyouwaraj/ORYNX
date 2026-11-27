package com.orynx.orchestrator.secrets;

/**
 * Cryptographic abstraction for encrypting and decrypting user secrets at rest.
 * Designed so future phases can plug in an external KMS without modifying SecretService.
 */
public interface SecretCipher {

    record EncryptedPayload(String ciphertextBase64, String ivBase64, int keyVersion) {}

    EncryptedPayload encrypt(String plaintext);

    String decrypt(String ciphertextBase64, String ivBase64, int keyVersion);
}
