package com.orynx.orchestrator.secrets;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * User-scoped encrypted secrets management service.
 * Guarantees:
 * - Strict userId ownership isolation on every read/write/delete.
 * - Metadata-only API responses; plaintext is never logged or returned.
 * - Fail-closed if SecretCipher master key is not configured.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SecretService {

    public static final int MAX_SECRET_VALUE_BYTES = 8_192;
    private static final Pattern VALID_SECRET_KEY = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    private final UserSecretRepository repository;
    private final SecretCipher cipher;

    @Transactional
    public SecretMetadataResponse createOrUpdateSecret(CreateSecretRequest request, Long userId) {
        requireUserId(userId);
        if (request == null || request.getSecretKey() == null || request.getSecretKey().isBlank()) {
            throw new IllegalArgumentException("secretKey is required");
        }
        String key = request.getSecretKey().trim();
        if (!VALID_SECRET_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid secretKey format: must match ^[A-Za-z0-9._-]{1,64}$");
        }
        if (request.getValue() == null || request.getValue().isEmpty()) {
            throw new IllegalArgumentException("Secret value must not be empty");
        }
        if (request.getValue().getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_VALUE_BYTES) {
            throw new IllegalArgumentException("Secret value exceeds maximum limit of " + MAX_SECRET_VALUE_BYTES + " bytes");
        }

        SecretCipher.EncryptedPayload encrypted = cipher.encrypt(request.getValue());
        Instant now = Instant.now();

        Optional<UserSecret> existingOpt = repository.findByUserIdAndSecretKey(userId, key);
        UserSecret entity;
        if (existingOpt.isPresent()) {
            entity = existingOpt.get();
            entity.setEncryptedValue(encrypted.ciphertextBase64());
            entity.setIv(encrypted.ivBase64());
            entity.setKeyVersion(encrypted.keyVersion());
            entity.setUpdatedAt(now);
        } else {
            entity = UserSecret.builder()
                    .userId(userId)
                    .secretKey(key)
                    .encryptedValue(encrypted.ciphertextBase64())
                    .iv(encrypted.ivBase64())
                    .keyVersion(encrypted.keyVersion())
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }
        UserSecret saved = repository.save(entity);
        log.info("Stored encrypted secret metadata key='{}' keyVersion={} for userId={}",
                saved.getSecretKey(), saved.getKeyVersion(), userId);
        return toMetadata(saved);
    }

    @Transactional(readOnly = true)
    public List<SecretMetadataResponse> listSecrets(Long userId) {
        requireUserId(userId);
        return repository.findByUserIdOrderBySecretKeyAsc(userId).stream()
                .map(this::toMetadata)
                .toList();
    }

    @Transactional
    public void deleteSecret(Long secretId, Long userId) {
        requireUserId(userId);
        UserSecret existing = repository.findByIdAndUserId(secretId, userId)
                .orElseThrow(() -> new IllegalArgumentException("Secret not found: " + secretId));
        repository.delete(existing);
        log.info("Deleted secret id={} key='{}' for userId={}", existing.getId(), existing.getSecretKey(), userId);
    }

    @Transactional(readOnly = true)
    public boolean existsForUser(Long userId, String secretKey) {
        if (userId == null || secretKey == null || secretKey.isBlank()) {
            return false;
        }
        return repository.existsByUserIdAndSecretKey(userId, secretKey.trim());
    }

    private void requireUserId(Long userId) {
        if (userId == null) {
            throw new IllegalStateException("Authenticated user context is required for secret operations");
        }
    }

    private SecretMetadataResponse toMetadata(UserSecret secret) {
        return SecretMetadataResponse.builder()
                .id(secret.getId())
                .secretKey(secret.getSecretKey())
                .keyVersion(secret.getKeyVersion())
                .createdAt(secret.getCreatedAt())
                .updatedAt(secret.getUpdatedAt())
                .build();
    }
}
