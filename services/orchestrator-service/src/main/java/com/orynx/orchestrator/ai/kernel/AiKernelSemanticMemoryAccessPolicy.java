package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Defense-in-depth organization-scoped semantic memory access gate for the AI Kernel.
 * Immutable after construction; empty allowlist denies all organizations (fail closed).
 * Never substitutes for {@link EnterpriseService} or memory-service authorization.
 */
public final class AiKernelSemanticMemoryAccessPolicy {

    private static final Pattern CANONICAL_ORG_ID_PATTERN = Pattern.compile("^[1-9][0-9]{0,18}$");

    public enum DenialReason {
        NONE,
        FEATURE_DISABLED,
        MISSING_USER,
        ENTERPRISE_UNAVAILABLE,
        ORG_MISSING,
        ORG_AMBIGUOUS,
        ORG_UNAUTHORIZED_OR_INACTIVE,
        ORG_NOT_ALLOWLISTED
    }

    public record AccessDecision(boolean allowed, DenialReason reason, Long authorizedOrgRefId) {}

    private final Set<Long> allowedOrgRefIds;

    public AiKernelSemanticMemoryAccessPolicy(String rawCommaSeparatedAllowedOrgRefIds) {
        this.allowedOrgRefIds = parseAllowedOrgRefIds(rawCommaSeparatedAllowedOrgRefIds);
    }

    public AiKernelSemanticMemoryAccessPolicy(List<String> rawAllowedOrgRefIds) {
        this.allowedOrgRefIds = parseAllowedOrgRefIds(rawAllowedOrgRefIds);
    }

    public Set<Long> getAllowedOrgRefIds() {
        return allowedOrgRefIds;
    }

    public boolean isOrgAllowlisted(Long orgRefId) {
        return orgRefId != null && orgRefId > 0 && allowedOrgRefIds.contains(orgRefId);
    }

    public AccessDecision evaluate(
            boolean semanticMemoryEnabled,
            Long userId,
            String orgKey,
            EnterpriseService enterpriseService
    ) {
        if (!semanticMemoryEnabled) {
            return new AccessDecision(false, DenialReason.FEATURE_DISABLED, null);
        }
        if (userId == null || userId <= 0) {
            return new AccessDecision(false, DenialReason.MISSING_USER, null);
        }
        if (enterpriseService == null) {
            return new AccessDecision(false, DenialReason.ENTERPRISE_UNAVAILABLE, null);
        }
        String normalizedOrgKey = (orgKey == null || orgKey.isBlank()) ? null : orgKey.trim();
        Long resolved;
        try {
            resolved = enterpriseService.resolveOrgForCreate(userId, normalizedOrgKey);
        } catch (UnauthorizedException ex) {
            return new AccessDecision(false, DenialReason.ORG_UNAUTHORIZED_OR_INACTIVE, null);
        } catch (AgentValidationException ex) {
            return new AccessDecision(false, DenialReason.ORG_AMBIGUOUS, null);
        }
        if (resolved == null || resolved <= 0) {
            return new AccessDecision(false, DenialReason.ORG_MISSING, null);
        }
        if (!allowedOrgRefIds.contains(resolved)) {
            return new AccessDecision(false, DenialReason.ORG_NOT_ALLOWLISTED, resolved);
        }
        return new AccessDecision(true, DenialReason.NONE, resolved);
    }

    public static Set<Long> parseAllowedOrgRefIds(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        String[] parts = raw.split(",", -1);
        return parseAllowedOrgRefIds(List.of(parts));
    }

    public static Set<Long> parseAllowedOrgRefIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<Long> parsed = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null) {
                throw new IllegalStateException(
                        "orynx.ai.kernel.semantic-memory.allowed-org-ref-ids must not contain null entries");
            }
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalStateException(
                        "orynx.ai.kernel.semantic-memory.allowed-org-ref-ids must not contain blank entries");
            }
            if (!CANONICAL_ORG_ID_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalStateException(
                        "orynx.ai.kernel.semantic-memory.allowed-org-ref-ids contains invalid organization ID");
            }
            final long id;
            try {
                id = Long.parseLong(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException(
                        "orynx.ai.kernel.semantic-memory.allowed-org-ref-ids contains out-of-range organization ID");
            }
            if (id <= 0) {
                throw new IllegalStateException(
                        "orynx.ai.kernel.semantic-memory.allowed-org-ref-ids must contain positive organization IDs");
            }
            parsed.add(id);
        }
        return Set.copyOf(parsed);
    }
}
