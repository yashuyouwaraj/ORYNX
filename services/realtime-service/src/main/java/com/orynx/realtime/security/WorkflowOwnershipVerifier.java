package com.orynx.realtime.security;

/**
 * Verifies whether an authenticated user owns a given workflow before allowing
 * a STOMP subscription to {@code /topic/workflows/{workflowId}[/tasks|/agent-messages]}.
 */
@FunctionalInterface
public interface WorkflowOwnershipVerifier {

    boolean ownsWorkflow(Long workflowId, Long userId, String bearerToken);
}
