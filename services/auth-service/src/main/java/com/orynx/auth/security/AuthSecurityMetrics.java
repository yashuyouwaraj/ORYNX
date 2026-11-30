package com.orynx.auth.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Step 36: Bounded security observability metrics for auth-service.
 * Never attaches email, username, userId, client IP, or JWT values as metric labels.
 */
@Component
public class AuthSecurityMetrics {

    private final MeterRegistry registry;

    public AuthSecurityMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordLoginAttempt(String outcome) {
        String safe = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "success", "failure", "throttled", "error" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.login.attempts")
                .tag("outcome", safe)
                .description("Total authentication login attempts by bounded outcome")
                .register(registry)
                .increment();
    }

    public void recordRegistration(String outcome) {
        String safe = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "success", "rejected_policy", "duplicate" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.registrations")
                .tag("outcome", safe)
                .description("Total user registration attempts by bounded outcome")
                .register(registry)
                .increment();
    }

    public void recordTokenRevoked(String scope) {
        String safe = switch (scope == null ? "" : scope.trim().toLowerCase()) {
            case "single", "user_all" -> scope.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.tokens.revoked")
                .tag("scope", safe)
                .description("Total JWT revocation operations by bounded scope")
                .register(registry)
                .increment();
    }

    public void recordAdminRoleChange(String action) {
        String safe = switch (action == null ? "" : action.trim().toLowerCase()) {
            case "bootstrap_admin", "role_updated" -> action.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.admin.role.changes")
                .tag("action", safe)
                .description("Total administrative role provisioning or change operations")
                .register(registry)
                .increment();
    }

    public void recordAuthorizationFailure(String reason) {
        String safe = switch (reason == null ? "" : reason.trim().toLowerCase()) {
            case "invalid_token", "revoked_token", "forbidden" -> reason.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.authorization.failures")
                .tag("reason", safe)
                .description("Total authentication or authorization rejections in auth-service")
                .register(registry)
                .increment();
    }

    public void recordSecurityInfraError(String component) {
        String safe = switch (component == null ? "" : component.trim().toLowerCase()) {
            case "abuse_protection", "revocation", "redis_revocation" -> component.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.security.infra.errors")
                .tag("component", safe)
                .description("Total fail-closed security infrastructure errors")
                .register(registry)
                .increment();
    }

    public void recordKeyRotation(String outcome) {
        String safe = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "rotated", "retired", "emergency_retired" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.key.rotations")
                .tag("outcome", safe)
                .description("Total signing key rotation and retirement events")
                .register(registry)
                .increment();
    }

    public void recordJwtValidationFailure(String reason) {
        String safe = switch (reason == null ? "" : reason.trim().toLowerCase()) {
            case "invalid_signature", "invalid_issuer", "invalid_audience", "expired",
                 "unknown_kid", "unsupported_alg", "missing_claims", "malformed", "revoked" -> reason.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.jwt.validation.failures")
                .tag("service", "auth-service")
                .tag("reason", safe)
                .description("Total JWT validation failures by bounded reason")
                .register(registry)
                .increment();
    }

    public void recordRevocationRedisOperation(String outcome) {
        String safe = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "write_ok", "write_error", "read_ok", "read_error" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.auth.revocation.redis.operations")
                .tag("outcome", safe)
                .description("Total Redis revocation operations by outcome")
                .register(registry)
                .increment();
    }
}
