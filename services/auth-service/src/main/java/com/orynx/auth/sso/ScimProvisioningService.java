package com.orynx.auth.sso;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Durable PostgreSQL-backed SCIM v2 provisioning service.
 * Tokens are stored ONLY as SHA-256 hashes; revocations are immediately visible to all instances.
 */
@Service
@RequiredArgsConstructor
public class ScimProvisioningService {

    public record ScimUser(String id, String orgKey, String userName, String role, boolean active) {}
    public record ScimGroup(String externalId, String orgKey, String displayName, String mappedRole) {}

    private final ScimTokenRepository tokenRepository;
    private final ScimGroupRepository groupRepository;
    private final ScimUserRepository userRepository;
    private final ScimAuditEventRepository auditRepository;

    @Transactional
    public String registerScimToken(String orgKey, String rawToken) {
        if (orgKey == null || orgKey.isBlank() || rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("orgKey and rawToken are required");
        }
        String normOrg = orgKey.trim().toLowerCase(Locale.ROOT);
        String hash = sha256Hex(rawToken.trim());
        tokenRepository.save(ScimTokenEntity.builder()
                .orgKey(normOrg)
                .tokenHash(hash)
                .active(true)
                .createdAt(System.currentTimeMillis())
                .build());
        audit(normOrg, "TOKEN_REGISTERED", hash.substring(0, 12), "SUCCESS", "SCIM token registered");
        return hash;
    }

    @Transactional(readOnly = true)
    public String authenticateToken(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new SecurityException("Missing SCIM bearer token");
        }
        String raw = authorizationHeader.substring(7).trim();
        if (raw.isEmpty()) {
            throw new SecurityException("Empty SCIM bearer token");
        }
        String hash = sha256Hex(raw);
        ScimTokenEntity token = tokenRepository.findByTokenHashAndActiveTrue(hash)
                .orElseThrow(() -> new SecurityException("Invalid or revoked SCIM token"));
        return token.getOrgKey();
    }

    @Transactional
    public void revokeToken(String rawToken) {
        String hash = sha256Hex(rawToken.trim());
        tokenRepository.findByTokenHash(hash).ifPresent(entity -> {
            entity.setActive(false);
            tokenRepository.save(entity);
            audit(entity.getOrgKey(), "TOKEN_REVOKED", hash.substring(0, 12), "SUCCESS", "SCIM token revoked");
        });
    }

    @Transactional
    public ScimGroup upsertGroup(String orgKey, String externalId, String displayName, String mappedRole) {
        String normOrg = orgKey.trim().toLowerCase(Locale.ROOT);
        String role = mappedRole != null ? mappedRole.trim().toUpperCase(Locale.ROOT) : "USER";
        long now = System.currentTimeMillis();
        ScimGroupEntity entity = groupRepository.findByOrgKeyAndExternalId(normOrg, externalId)
                .orElseGet(() -> ScimGroupEntity.builder()
                        .orgKey(normOrg)
                        .externalId(externalId)
                        .createdAt(now)
                        .build());
        entity.setDisplayName(displayName != null ? displayName.trim() : externalId);
        entity.setMappedRole(role);
        groupRepository.save(entity);
        audit(normOrg, "GROUP_UPSERT", externalId, "SUCCESS", "mappedRole=" + role);
        return new ScimGroup(entity.getExternalId(), entity.getOrgKey(), entity.getDisplayName(), entity.getMappedRole());
    }

    @Transactional
    public ScimUser provisionUser(String orgKey, String userName, String groupExternalId) {
        if (userName == null || userName.isBlank()) {
            throw new IllegalArgumentException("userName is required");
        }
        String normOrg = orgKey.trim().toLowerCase(Locale.ROOT);
        String normUser = userName.trim().toLowerCase(Locale.ROOT);
        String role = "USER";
        if (groupExternalId != null && !groupExternalId.isBlank()) {
            role = groupRepository.findByOrgKeyAndExternalId(normOrg, groupExternalId.trim())
                    .map(ScimGroupEntity::getMappedRole)
                    .orElse("USER");
        }
        long now = System.currentTimeMillis();
        Optional<ScimUserEntity> existing = userRepository.findByOrgKeyAndUserName(normOrg, normUser);
        ScimUserEntity entity;
        if (existing.isPresent()) {
            entity = existing.get();
            entity.setRole(role);
            entity.setActive(true);
            entity.setUpdatedAt(now);
        } else {
            entity = ScimUserEntity.builder()
                    .scimUserId("scim-" + UUID.randomUUID().toString().substring(0, 10))
                    .orgKey(normOrg)
                    .userName(normUser)
                    .role(role)
                    .active(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }
        entity = userRepository.save(entity);
        audit(normOrg, "USER_PROVISION", entity.getScimUserId(), "SUCCESS", "role=" + role);
        return toUser(entity);
    }

    @Transactional(readOnly = true)
    public List<ScimUser> listUsers(String orgKey) {
        return userRepository.findByOrgKeyOrderByCreatedAtDescIdDesc(orgKey.trim().toLowerCase(Locale.ROOT))
                .stream().map(ScimProvisioningService::toUser).toList();
    }

    @Transactional
    public ScimUser deactivateUser(String orgKey, String userId) {
        String normOrg = orgKey.trim().toLowerCase(Locale.ROOT);
        ScimUserEntity entity = userRepository.findByScimUserId(userId)
                .filter(u -> Objects.equals(u.getOrgKey(), normOrg))
                .orElseThrow(() -> new NoSuchElementException("SCIM user not found in organization"));
        entity.setActive(false);
        entity.setUpdatedAt(System.currentTimeMillis());
        entity = userRepository.save(entity);
        audit(normOrg, "USER_DEACTIVATE", entity.getScimUserId(), "SUCCESS", "User deactivated");
        return toUser(entity);
    }

    private void audit(String orgKey, String action, String targetId, String outcome, String detail) {
        auditRepository.save(ScimAuditEventEntity.builder()
                .eventId("saud-" + UUID.randomUUID().toString().substring(0, 12))
                .orgKey(orgKey)
                .action(action)
                .targetId(targetId)
                .outcome(outcome)
                .detail(detail)
                .createdAt(System.currentTimeMillis())
                .build());
    }

    private static ScimUser toUser(ScimUserEntity e) {
        return new ScimUser(e.getScimUserId(), e.getOrgKey(), e.getUserName(), e.getRole(), e.isActive());
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
