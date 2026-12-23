package com.orynx.orchestrator.httptrigger;

import java.util.List;
import java.util.Map;

public final class HttpSyncTriggerDtos {

    private HttpSyncTriggerDtos() {}

    public record CreateHttpTriggerRequest(
            Long workflowId,
            String triggerKey,
            String name,
            HttpSyncTrigger.HttpTriggerMethod httpMethod,
            HttpSyncTrigger.AuthMode authMode,
            String apiKey,
            Integer responseStatus,
            Integer responseTimeoutMs,
            Integer maxConcurrent,
            Map<String, String> responseHeaders,
            String responseFieldPath,
            List<String> requiredFields
    ) {}

    public record UpdateHttpTriggerRequest(
            String name,
            HttpSyncTrigger.HttpTriggerMethod httpMethod,
            HttpSyncTrigger.AuthMode authMode,
            Integer responseStatus,
            Integer responseTimeoutMs,
            Integer maxConcurrent,
            Map<String, String> responseHeaders,
            String responseFieldPath,
            List<String> requiredFields
    ) {}

    public record HttpTriggerResponse(
            Long id,
            Long userId,
            Long workflowId,
            String triggerKey,
            String name,
            String httpMethod,
            String authMode,
            int responseStatus,
            int responseTimeoutMs,
            int maxConcurrent,
            Map<String, String> responseHeaders,
            String responseFieldPath,
            List<String> requiredFields,
            boolean enabled,
            String invokePath,
            Long createdAt,
            Long updatedAt,
            String apiKey
    ) {}
}
