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

@Component
public class GoogleConnectorTaskHandler implements TaskHandler {

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final String orchestratorBaseUrl;
    private final String internalServiceAuthToken;
    private HttpExecutor httpExecutor;

    @Autowired
    public GoogleConnectorTaskHandler(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken
    ) {
        this.orchestratorBaseUrl = orchestratorBaseUrl != null
                ? orchestratorBaseUrl.replaceAll("/+$", "")
                : "http://localhost:8082";
        this.internalServiceAuthToken = internalServiceAuthToken != null
                ? internalServiceAuthToken.trim()
                : "";
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public String getTaskType() {
        return "GOOGLE_CONNECTOR";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawConnectionId = cfg.get("connectionId");
        String operation = cfg.get("operation") != null ? String.valueOf(cfg.get("operation")).trim() : "";
        if (!(rawConnectionId instanceof Number num) || num.longValue() <= 0) {
            return TaskHandlerResult.nonRetryableFailed("GOOGLE_CONNECTOR requires positive 'connectionId'");
        }
        if (operation.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("GOOGLE_CONNECTOR requires 'operation'");
        }
        if (context.getUserId() == null) {
            return TaskHandlerResult.nonRetryableFailed("GOOGLE_CONNECTOR requires userId in execution context");
        }

        Map<String, Object> parameters = cfg.get("parameters") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : Map.of();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("operation", operation);
        body.put("parameters", parameters);
        if (context.getRunExecutionId() != null) {
            body.put("executionId", context.getRunExecutionId());
        }
        if (context.getTaskKey() != null && !context.getTaskKey().isBlank()) {
            body.put("taskKey", context.getTaskKey());
        }

        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(orchestratorBaseUrl
                            + "/api/v1/internal/ownership/connectors/connections/" + num.longValue() + "/execute"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header("X-User-Id", String.valueOf(context.getUserId()))
                    .POST(HttpRequest.BodyPublishers.ofString(
                            JSON_MAPPER.writeValueAsString(body), StandardCharsets.UTF_8));
            if (!internalServiceAuthToken.isBlank()) {
                builder.header("X-Service-Auth", internalServiceAuthToken);
            }

            HttpResponse<String> response = httpExecutor.send(builder.build());
            int status = response.statusCode();
            if (status == 400 || status == 401 || status == 403 || status == 404 || status == 409) {
                return TaskHandlerResult.nonRetryableFailed(
                        "GOOGLE_CONNECTOR rejected (" + status + "): " + response.body());
            }
            if (status < 200 || status >= 300) {
                return TaskHandlerResult.failed("GOOGLE_CONNECTOR transient error (" + status + ")");
            }
            Map<String, Object> result = JSON_MAPPER.readValue(response.body(), MAP_TYPE);
            return TaskHandlerResult.ok(result);
        } catch (Exception e) {
            return TaskHandlerResult.failed("GOOGLE_CONNECTOR failed: " + e.getMessage());
        }
    }
}
