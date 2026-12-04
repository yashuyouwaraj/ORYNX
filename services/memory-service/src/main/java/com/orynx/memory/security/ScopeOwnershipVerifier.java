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
}
