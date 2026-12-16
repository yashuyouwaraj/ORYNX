package com.orynx.auth.security;

import com.orynx.auth.auth.AuthSigningKeyManager;
import com.orynx.auth.common.response.ApiResponse;
import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Step 36: ADMIN-only identity governance endpoints for audited role assignment
 * and targeted per-user token revocation.
 */
@RestController
@RequestMapping("/api/v1/admin/auth")
@RequiredArgsConstructor
@Slf4j
public class AdminAuthController {

    private static final long ADMIN_ROLE_ADVISORY_LOCK_KEY = 360001L;

    private final UserRepository userRepository;
    private final AuthRoleAuditRepository roleAuditRepository;
    private final TokenRevocationService tokenRevocationService;

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private AuthSecurityMetrics metrics;

    @Autowired(required = false)
    private AuthSigningKeyManager signingKeyManager;

    @GetMapping("/summary")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> getAdminSummary() {
        long totalUsers = userRepository.count();
        long adminCount = userRepository.countByRoleIgnoreCase("ADMIN");
        long userCount = Math.max(0L, totalUsers - adminCount);
        long recentAuditCount = roleAuditRepository.count();
        String activeKeyId = null;
        int keyCount = 0;
        if (signingKeyManager != null) {
            Map<String, Object> keyMeta = signingKeyManager.getKeyMetadata();
            Object ak = keyMeta.get("activeKeyId");
            activeKeyId = ak != null ? String.valueOf(ak) : null;
            Object keysObj = keyMeta.get("verificationKeys");
            if (keysObj instanceof List<?> list) {
                keyCount = list.size();
            }
        }
        Map<String, Object> summary = new java.util.LinkedHashMap<>();
        summary.put("totalUsers", totalUsers);
        summary.put("adminCount", adminCount);
        summary.put("userCount", userCount);
        summary.put("recentAuditCount", recentAuditCount);
        summary.put("activeKeyId", activeKeyId);
        summary.put("keyCount", keyCount);
        return ApiResponse.<Map<String, Object>>builder()
                .success(true)
                .message("Admin auth summary retrieved")
                .data(summary)
                .build();
    }

    @GetMapping("/users")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Page<AdminUserSummary>> listUsers(
            @RequestParam(name = "search", required = false) String search,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.ASC, "id"));
        Page<User> usersPage = (search != null && !search.isBlank())
                ? userRepository.findByEmailContainingIgnoreCase(search.trim(), pageable)
                : userRepository.findAll(pageable);
        Page<AdminUserSummary> mapped = usersPage.map(u -> new AdminUserSummary(
                u.getId(),
                u.getEmail(),
                u.getRole(),
                u.isEnabled(),
                u.getTokensValidAfter()
        ));
        return ApiResponse.<Page<AdminUserSummary>>builder()
                .success(true)
                .message("Admin users retrieved")
                .data(mapped)
                .build();
    }

    @GetMapping("/role-audits")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<List<AuthRoleAudit>> listRecentRoleAudits() {
        return ApiResponse.<List<AuthRoleAudit>>builder()
                .success(true)
                .message("Recent role audit logs retrieved")
                .data(roleAuditRepository.findTop50ByOrderByCreatedAtDesc())
                .build();
    }

    @PostMapping("/users/{userId}/role")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<AuthRoleAudit> updateUserRole(
            @PathVariable("userId") Long userId,
            @Valid @RequestBody RoleUpdateRequest request,
            Authentication authentication
    ) {
        String normalizedRole = request.getRole().trim().toUpperCase(Locale.ROOT);
        if (!"USER".equals(normalizedRole) && !"ADMIN".equals(normalizedRole)) {
            throw new IllegalArgumentException("Role must be USER or ADMIN");
        }

        // Serialize concurrent ADMIN role transitions across instances to prevent last-ADMIN race
        if (jdbcTemplate != null) {
            jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, ADMIN_ROLE_ADVISORY_LOCK_KEY);
        }

        User target = userRepository.findById(userId)
                .orElseThrow(() -> new AuthSecurityExceptions.UserNotFoundException("User not found: " + userId));

        String previousRole = target.getRole();
        if ("ADMIN".equalsIgnoreCase(previousRole) && "USER".equals(normalizedRole)) {
            long adminCount = userRepository.countByRoleIgnoreCase("ADMIN");
            if (adminCount <= 1) {
                throw new AuthSecurityExceptions.ForbiddenOperationException(
                        "Cannot demote the last remaining ADMIN account"
                );
            }
        }

        String actor = authentication != null && authentication.getName() != null
                ? "admin:" + authentication.getName()
                : "admin:unknown";

        Instant validAfter = Instant.now();
        target.setRole(normalizedRole);
        target.setTokensValidAfter(validAfter);
        userRepository.saveAndFlush(target);
        tokenRevocationService.publishUserValidAfterToRedis(target.getId(), validAfter);

        AuthRoleAudit audit = roleAuditRepository.saveAndFlush(AuthRoleAudit.builder()
                .targetUserId(target.getId())
                .targetEmail(target.getEmail())
                .previousRole(previousRole)
                .newRole(normalizedRole)
                .initiatedBy(actor)
                .action("ROLE_UPDATED")
                .reason(request.getReason().trim())
                .createdAt(Instant.now())
                .build());

        if (metrics != null) {
            metrics.recordAdminRoleChange("role_updated");
        }
        log.info("ADMIN role update: targetUserId={}, {} -> {}, initiatedBy={}",
                target.getId(), previousRole, normalizedRole, actor);

        return ApiResponse.<AuthRoleAudit>builder()
                .success(true)
                .message("User role updated")
                .data(audit)
                .build();
    }

    @PostMapping("/users/{userId}/revoke")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> revokeUserTokens(
            @PathVariable("userId") Long userId,
            @RequestBody(required = false) RevokeRequest request,
            Authentication authentication
    ) {
        String actor = authentication != null && authentication.getName() != null
                ? "admin:" + authentication.getName()
                : "admin:unknown";
        String reason = (request != null && request.getReason() != null && !request.getReason().isBlank())
                ? request.getReason().trim()
                : "ADMIN_REVOCATION";
        Instant revokedAt = tokenRevocationService.revokeAllUserTokens(userId, actor, reason);
        return ApiResponse.<Map<String, Object>>builder()
                .success(true)
                .message("User tokens revoked")
                .data(Map.of("userId", userId, "tokensValidAfter", revokedAt.toString()))
                .build();
    }

    @GetMapping("/users/{userId}/role-audit")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<List<AuthRoleAudit>> getRoleAudit(@PathVariable("userId") Long userId) {
        if (!userRepository.existsById(userId)) {
            throw new AuthSecurityExceptions.UserNotFoundException("User not found: " + userId);
        }
        return ApiResponse.<List<AuthRoleAudit>>builder()
                .success(true)
                .message("Role audit history retrieved")
                .data(roleAuditRepository.findByTargetUserIdOrderByCreatedAtAsc(userId))
                .build();
    }

    @GetMapping("/keys")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> getSigningKeyMetadata() {
        if (signingKeyManager == null) {
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException("Signing key manager unavailable", null);
        }
        return ApiResponse.<Map<String, Object>>builder()
                .success(true)
                .message("Signing key metadata retrieved")
                .data(signingKeyManager.getKeyMetadata())
                .build();
    }

    @PostMapping("/keys/rotate")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> rotateSigningKey(
            @RequestBody(required = false) KeyRotateRequest request,
            Authentication authentication
    ) {
        if (signingKeyManager == null) {
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException("Signing key manager unavailable", null);
        }
        String requestedKid = request != null ? request.getKid() : null;
        String newKid = signingKeyManager.rotateSigningKey(requestedKid);
        String actor = authentication != null && authentication.getName() != null
                ? "admin:" + authentication.getName()
                : "admin:unknown";
        log.info("ADMIN rotated RS256 signing key to kid={} by actor={}", newKid, actor);
        return ApiResponse.<Map<String, Object>>builder()
                .success(true)
                .message("Signing key rotated")
                .data(signingKeyManager.getKeyMetadata())
                .build();
    }

    @PostMapping("/keys/{kid}/retire")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> retireVerificationKey(
            @PathVariable("kid") String kid,
            @RequestParam(name = "emergency", defaultValue = "false") boolean emergency,
            Authentication authentication
    ) {
        if (signingKeyManager == null) {
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException("Signing key manager unavailable", null);
        }
        String replacementKid = signingKeyManager.retireVerificationKey(kid, emergency);
        String actor = authentication != null && authentication.getName() != null
                ? "admin:" + authentication.getName()
                : "admin:unknown";
        log.warn("ADMIN retired RS256 key kid={} (emergency={}, replacementKid={}) by actor={}",
                kid, emergency, replacementKid, actor);
        return ApiResponse.<Map<String, Object>>builder()
                .success(true)
                .message("Verification key retired")
                .data(signingKeyManager.getKeyMetadata())
                .build();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class KeyRotateRequest {
        @Size(max = 64, message = "Key id must not exceed 64 characters")
        private String kid;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RoleUpdateRequest {
        @NotBlank(message = "Role must not be blank")
        private String role;

        @NotBlank(message = "Reason must not be blank")
        @Size(max = 512, message = "Reason must not exceed 512 characters")
        private String reason;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RevokeRequest {
        @Size(max = 512, message = "Reason must not exceed 512 characters")
        private String reason;
    }

    public record AdminUserSummary(
            Long id,
            String email,
            String role,
            boolean enabled,
            Instant tokensValidAfter
    ) {}
}
