package com.orynx.orchestrator.secrets;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.MembershipStatus;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseAuditEventEntity;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseAuditEventRepository;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseMembershipEntity;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseMembershipRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * User-scoped encrypted secrets management service with lifecycle (expiry/revocation),
 * optional authorized organization scope, and secret-safe auditing.
 * Guarantees:
 * - Strict userId ownership isolation on every read/write/revoke/delete.
 * - Organization-scoped metadata requires ACTIVE enterprise membership; never inferred from orgId alone.
 * - Metadata-only API responses; plaintext, ciphertext, IV, and keys are never logged or returned.
 * - Fail-closed if SecretCipher master key or key ring is invalid/missing.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SecretService {

    public static final int MAX_SECRET_VALUE_BYTES = 8_192;
    private static final Pattern VALID_SECRET_KEY = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    private final UserSecretRepository repository;
    private final SecretCipher cipher;

    private EnterpriseMembershipRepository membershipRepository;
    private EnterpriseAuditEventRepository auditEventRepository;
    private Clock clock = Clock.systemUTC();

    @Autowired(required = false)
    void setEnterpriseMembershipRepository(EnterpriseMembershipRepository membershipRepository) {
        this.membershipRepository = membershipRepository;
    }

    @Autowired(required = false)
    void setEnterpriseAuditEventRepository(EnterpriseAuditEventRepository auditEventRepository) {
        this.auditEventRepository = auditEventRepository;
    }

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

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

        Instant now = Instant.now(clock);
        if (request.getExpiresAt() != null && !request.getExpiresAt().isAfter(now)) {
            throw new IllegalArgumentException("expiresAt must be a future UTC timestamp");
        }
        if (request.getOrgId() != null) {
            requireActiveOrgMembership(request.getOrgId(), userId, "SECRET_WRITE");
        }

        SecretCipher.EncryptedPayload encrypted = cipher.encrypt(request.getValue());

        Optional<UserSecret> existingOpt = repository.findByUserIdAndSecretKey(userId, key);
        UserSecret entity;
        boolean isUpdate = existingOpt.isPresent();
        if (isUpdate) {
            entity = existingOpt.get();
            // Do not silently convert a user-owned secret to org-shared unless caller explicitly passes authorized orgId
            if (request.getOrgId() != null) {
                entity.setOrgId(request.getOrgId());
            }
            entity.setEncryptedValue(encrypted.ciphertextBase64());
            entity.setIv(encrypted.ivBase64());
            entity.setKeyVersion(encrypted.keyVersion());
            entity.setExpiresAt(request.getExpiresAt());
            entity.setRevokedAt(null);
            entity.setUpdatedAt(now);
        } else {
            entity = UserSecret.builder()
                    .userId(userId)
                    .orgId(request.getOrgId())
                    .secretKey(key)
                    .encryptedValue(encrypted.ciphertextBase64())
                    .iv(encrypted.ivBase64())
                    .keyVersion(encrypted.keyVersion())
                    .expiresAt(request.getExpiresAt())
                    .revokedAt(null)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }
        UserSecret saved = repository.save(entity);
        recordAudit(
                isUpdate ? "SECRET_UPDATED" : "SECRET_CREATED",
                saved.getId(),
                userId,
                saved.getOrgId(),
                "ALLOW",
                "OK",
                now
        );
        return toMetadata(saved, now);
    }

    @Transactional(readOnly = true)
    public List<SecretMetadataResponse> listSecrets(Long userId) {
        return listSecrets(userId, null);
    }

    @Transactional(readOnly = true)
    public List<SecretMetadataResponse> listSecrets(Long userId, Long orgId) {
        requireUserId(userId);
        Instant now = Instant.now(clock);
        if (orgId != null) {
            requireActiveOrgMembership(orgId, userId, "SECRET_LIST");
            return repository.findByOrgIdOrderBySecretKeyAsc(orgId).stream()
                    .map(s -> toMetadata(s, now))
                    .toList();
        }
        return repository.findByUserIdOrderBySecretKeyAsc(userId).stream()
                .map(s -> toMetadata(s, now))
                .toList();
    }

    @Transactional
    public SecretMetadataResponse revokeSecret(Long secretId, Long userId) {
        requireUserId(userId);
        Instant now = Instant.now(clock);
        UserSecret existing = repository.findByIdAndUserId(secretId, userId)
                .orElseThrow(() -> {
                    recordAudit("SECRET_REVOKE", secretId, userId, null, "DENY", "NOT_FOUND_OR_UNAUTHORIZED", now);
                    return new SecretNotFoundException("Secret not found");
                });
        if (existing.getRevokedAt() == null) {
            existing.setRevokedAt(now);
            existing.setUpdatedAt(now);
            existing = repository.save(existing);
            recordAudit("SECRET_REVOKED", existing.getId(), userId, existing.getOrgId(), "ALLOW", "REVOKED", now);
        } else {
            recordAudit("SECRET_REVOKED", existing.getId(), userId, existing.getOrgId(), "ALLOW", "ALREADY_REVOKED", now);
        }
        return toMetadata(existing, now);
    }

    @Transactional
    public void deleteSecret(Long secretId, Long userId) {
        requireUserId(userId);
        Instant now = Instant.now(clock);
        UserSecret existing = repository.findByIdAndUserId(secretId, userId)
                .orElseThrow(() -> {
                    recordAudit("SECRET_DELETE", secretId, userId, null, "DENY", "NOT_FOUND_OR_UNAUTHORIZED", now);
                    return new SecretNotFoundException("Secret not found");
                });
        repository.delete(existing);
        recordAudit("SECRET_DELETED", existing.getId(), userId, existing.getOrgId(), "ALLOW", "DELETED", now);
    }

    @Transactional(readOnly = true)
    public boolean existsForUser(Long userId, String secretKey) {
        if (userId == null || secretKey == null || secretKey.isBlank()) {
            return false;
        }
        Instant now = Instant.now(clock);
        return repository.findByUserIdAndSecretKey(userId, secretKey.trim())
                .map(s -> isActive(s, now))
                .orElse(false);
    }

    private void requireActiveOrgMembership(Long orgId, Long userId, String action) {
        Instant now = Instant.now(clock);
        if (orgId <= 0 || membershipRepository == null) {
            recordAudit(action, null, userId, orgId, "DENY", "ORG_AUTH_UNAVAILABLE", now);
            throw new SecretAccessDeniedException("Access denied for organization scope");
        }
        Optional<EnterpriseMembershipEntity> membership = membershipRepository.findByOrgRefIdAndUserId(orgId, userId);
        if (membership.isEmpty() || membership.get().getStatus() != MembershipStatus.ACTIVE) {
            recordAudit(action, null, userId, orgId, "DENY", "NOT_ORG_MEMBER", now);
            throw new SecretAccessDeniedException("Access denied for organization scope");
        }
    }

    private void recordAudit(
            String action,
            Long secretId,
            Long userId,
            Long orgId,
            String outcome,
            String reason,
            Instant now
    ) {
        log.info("SECRET_AUDIT action={} secretId={} userId={} orgId={} outcome={} reason={} ts={}",
                action, secretId, userId, orgId, outcome, reason, now);
        if (orgId != null && auditEventRepository != null) {
            String details = "{\"secretId\":" + (secretId != null ? secretId : "null")
                    + ",\"reason\":\"" + reason + "\"}";
            auditEventRepository.save(EnterpriseAuditEventEntity.builder()
                    .orgRefId(orgId)
                    .userId(userId)
                    .action(action)
                    .resourceType("USER_SECRET")
                    .resourceId(secretId != null ? String.valueOf(secretId) : null)
                    .outcome(outcome)
                    .policyDecision(reason)
                    .detailsJson(details)
                    .createdAt(now.toEpochMilli())
                    .build());
        }
    }

    private boolean isActive(UserSecret secret, Instant now) {
        if (secret.getRevokedAt() != null) {
            return false;
        }
        return secret.getExpiresAt() == null || secret.getExpiresAt().isAfter(now);
    }

    private void requireUserId(Long userId) {
        if (userId == null) {
            throw new IllegalStateException("Authenticated user context is required for secret operations");
        }
    }

    private SecretMetadataResponse toMetadata(UserSecret secret, Instant now) {
        return SecretMetadataResponse.builder()
                .id(secret.getId())
                .orgId(secret.getOrgId())
                .secretKey(secret.getSecretKey())
                .keyVersion(secret.getKeyVersion())
                .expiresAt(secret.getExpiresAt())
                .revokedAt(secret.getRevokedAt())
                .lastUsedAt(secret.getLastUsedAt())
                .active(isActive(secret, now))
                .createdAt(secret.getCreatedAt())
                .updatedAt(secret.getUpdatedAt())
                .build();
    }
}
