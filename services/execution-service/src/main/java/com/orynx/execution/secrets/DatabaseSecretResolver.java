package com.orynx.execution.secrets;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Read-only runtime secret resolver for execution-service.
 * Enforces owner isolation, UTC expiration, revocation, key-version-aware decryption,
 * fail-closed error handling, and secret-safe structured audit logging.
 * Cross-user org-shared secret resolution remains disabled until WS-3 passes verified org membership.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DatabaseSecretResolver implements SecretResolver {

    private final ExecutionUserSecretRepository repository;
    private final SecretCipher cipher;
    private Clock clock = Clock.systemUTC();

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> resolve(Long userId, String secretKey) {
        Instant now = Instant.now(clock);
        if (userId == null || secretKey == null || secretKey.isBlank()) {
            audit(null, userId, null, "DENY", "INVALID_CONTEXT", now);
            return Optional.empty();
        }
        String trimmedKey = secretKey.trim();
        Optional<ExecutionUserSecret> secretOpt = repository.findByUserIdAndSecretKey(userId, trimmedKey);
        if (secretOpt.isEmpty()) {
            audit(null, userId, null, "DENY", "NOT_FOUND", now);
            return Optional.empty();
        }
        ExecutionUserSecret secret = secretOpt.get();
        if (secret.getRevokedAt() != null) {
            audit(secret.getId(), userId, secret.getOrgId(), "DENY", "REVOKED", now);
            return Optional.empty();
        }
        if (secret.getExpiresAt() != null && !secret.getExpiresAt().isAfter(now)) {
            audit(secret.getId(), userId, secret.getOrgId(), "DENY", "EXPIRED", now);
            return Optional.empty();
        }
        int keyVersion = secret.getKeyVersion() != null ? secret.getKeyVersion() : 1;
        try {
            String plaintext = cipher.decrypt(secret.getEncryptedValue(), secret.getIv(), keyVersion);
            audit(secret.getId(), userId, secret.getOrgId(), "ALLOW", "OK", now);
            return Optional.of(plaintext);
        } catch (IllegalStateException ex) {
            String reason = (ex.getMessage() != null && ex.getMessage().contains("key version"))
                    ? "UNKNOWN_KEY_VERSION"
                    : "DECRYPT_FAILED";
            audit(secret.getId(), userId, secret.getOrgId(), "DENY", reason, now);
            throw ex;
        }
    }

    private void audit(Long secretId, Long userId, Long orgId, String outcome, String reason, Instant now) {
        log.info("SECRET_AUDIT event=SECRET_RESOLVE secretId={} userId={} orgId={} outcome={} reason={} ts={}",
                secretId, userId, orgId, outcome, reason, now);
    }
}
