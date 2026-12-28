package com.orynx.execution.http;

import java.util.List;

/**
 * Execution-service port for synchronous trusted governance authorization before HTTP_CALL dispatch (WS-3R).
 */
public interface HttpGovernanceClient {

    record GovernanceRequest(
            String orgKey,
            Long userId,
            Long missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            Long expectedGeneration,
            Long approvalWaitId,
            String method,
            String url,
            String bodyTemplate,
            List<String> secretRefs
    ) {}

    record GovernanceDecision(
            boolean authorized,
            boolean approvalRequired,
            boolean unavailable,
            String decision,
            String reason,
            String actionHash,
            Long policyVersion,
            Long consumedWaitId,
            String safeSummary
    ) {}

    GovernanceDecision authorize(GovernanceRequest request);
}
