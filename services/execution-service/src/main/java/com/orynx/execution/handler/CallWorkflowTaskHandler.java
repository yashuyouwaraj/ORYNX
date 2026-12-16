package com.orynx.execution.handler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Invokes a child workflow via orchestrator-service's internal ownership-checked
 * call-workflow endpoint (reusing WorkflowService.startTriggeredExecution + chain depth/cycle guards).
 */
@Component
public class CallWorkflowTaskHandler implements TaskHandler {

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final String orchestratorBaseUrl;
    private final String internalServiceAuthToken;
    private HttpExecutor httpExecutor;

    @Autowired
    public CallWorkflowTaskHandler(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken
    ) {
        this.orchestratorBaseUrl = orchestratorBaseUrl != null ? orchestratorBaseUrl.replaceAll("/+$", "") : "http://localhost:8082";
        this.internalServiceAuthToken = internalServiceAuthToken != null ? internalServiceAuthToken.trim() : "";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public String getTaskType() {
        return "CALL_WORKFLOW";
    }

    @Override
    @SuppressWarnings("unchecked")
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawTargetId = cfg.get("targetWorkflowId");
        if (!(rawTargetId instanceof Number num) || num.longValue() <= 0) {
            return TaskHandlerResult.nonRetryableFailed("CALL_WORKFLOW requires positive integer 'targetWorkflowId'");
        }
        long targetWorkflowId = num.longValue();
        if (context.getUserId() == null) {
            return TaskHandlerResult.nonRetryableFailed("CALL_WORKFLOW requires userId in execution context");
        }

        Integer versionNumber = cfg.get("versionNumber") instanceof Number vn ? vn.intValue() : null;
        String versionPolicy = cfg.get("versionPolicy") != null ? String.valueOf(cfg.get("versionPolicy")) : "LATEST";
        Map<String, Object> inputMapping = cfg.get("input") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>();

        String idempotencyKey = "call-wf:" + context.getRunExecutionId() + ":" + context.getTaskKey();
        if (idempotencyKey.length() > 128) {
            idempotencyKey = idempotencyKey.substring(0, 128);
        }

        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("parentExecutionId", context.getRunExecutionId());
        bodyMap.put("versionNumber", versionNumber);
        bodyMap.put("input", inputMapping);
        bodyMap.put("idempotencyKey", idempotencyKey);

        try {
            String jsonBody = JSON_MAPPER.writeValueAsString(bodyMap);
            String url = orchestratorBaseUrl + "/api/v1/internal/ownership/workflows/" + targetWorkflowId + "/call-workflow";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("X-User-Id", String.valueOf(context.getUserId()))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (!internalServiceAuthToken.isBlank()) {
                reqBuilder.header("X-Service-Auth", internalServiceAuthToken);
            }

            HttpResponse<String> response = httpExecutor.send(reqBuilder.build());
            int status = response.statusCode();
            if (status == 400 || status == 401 || status == 403 || status == 404 || status == 409) {
                return TaskHandlerResult.nonRetryableFailed(
                        "CALL_WORKFLOW rejected by orchestrator (" + status + "): " + response.body());
            }
            if (status < 200 || status >= 300) {
                return TaskHandlerResult.failed(
                        "CALL_WORKFLOW transient orchestrator error (" + status + ")");
            }

            Map<String, Object> respMap = JSON_MAPPER.readValue(response.body(), MAP_TYPE);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("targetWorkflowId", targetWorkflowId);
            out.put("childExecutionId", respMap.get("childExecutionId"));
            out.put("childStatus", respMap.get("status"));
            out.put("versionPolicy", versionPolicy);
            out.put("versionNumber", respMap.get("versionNumber"));
            out.put("idempotencyKey", idempotencyKey);
            return TaskHandlerResult.ok(out);
        } catch (Exception e) {
            return TaskHandlerResult.failed("CALL_WORKFLOW failed: " + e.getMessage());
        }
    }
}
