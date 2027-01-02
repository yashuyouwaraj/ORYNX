package com.orynx.memory.security;

/**
 * Verifies tenant ownership of workflow, execution, and agent scope keys/provenance
 * without coupling memory-service directly to orchestrator-service database tables.
 * Implementations MUST fail closed when the authoritative owner service is unreachable.
 */
public interface ScopeOwnershipVerifier {

    boolean ownsWorkflow(Long userId, Long workflowId, String bearerToken);

    boolean ownsExecution(Long userId, Long executionId, Long workflowId, String bearerToken);

    boolean ownsAgent(Long userId, String agentKey, boolean requireActive, String bearerToken);

    /** Resolves authoritative orgRefId for a workflow when supported by the verifier. */
    default Long resolveWorkflowOrgRefId(Long userId, Long workflowId, String bearerToken) {
        return null;
    }

    /** Resolves authoritative orgRefId for an execution when supported by the verifier. */
    default Long resolveExecutionOrgRefId(Long userId, Long executionId, Long workflowId, String bearerToken) {
        return null;
    }

    /**
     * Authoritatively resolves and validates an organization context (by orgKey or orgRefId).
     * Implementations MUST verify ACTIVE membership and ACTIVE organization status and fail closed.
     */
    default Long resolveAuthorizedOrgRefId(Long userId, String orgKey, Long assertedOrgRefId, String bearerToken) {
        return null;
    }

    /**
     * Authoritatively filters a batch of organization reference IDs down to those
     * where {@code userId} currently holds ACTIVE membership in an ACTIVE organization.
     * Implementations MUST fail closed (returning empty set) on auth or transport failures.
     */
    default java.util.Set<Long> filterAuthorizedOrgRefIds(
            Long userId, java.util.Set<Long> orgRefIds, String bearerToken
    ) {
        if (userId == null || userId <= 0 || orgRefIds == null || orgRefIds.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Set<Long> allowed = new java.util.HashSet<>();
        for (Long orgId : orgRefIds) {
            if (orgId == null || orgId <= 0) {
                continue;
            }
            try {
                Long resolved = resolveAuthorizedOrgRefId(userId, null, orgId, bearerToken);
                if (orgId.equals(resolved)) {
                    allowed.add(orgId);
                }
            } catch (com.orynx.memory.exception.UnauthorizedException ignored) {
                // Fail closed per orgId.
            }
        }
        return allowed;
    }
}
