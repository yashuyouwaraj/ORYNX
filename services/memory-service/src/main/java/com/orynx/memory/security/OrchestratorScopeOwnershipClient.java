package com.orynx.memory.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

/**
 * Delegates WORKFLOW, EXECUTION, and AGENT ownership verification to {@code orchestrator-service}.
 * Fails closed on non-200 responses, timeouts, or network errors.
 */
@Service
@Slf4j
public class OrchestratorScopeOwnershipClient implements ScopeOwnershipVerifier {

    private final String orchestratorBaseUrl;
    private final Duration requestTimeout;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OrchestratorScopeOwnershipClient(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.orchestrator.ownership-timeout-ms:2000}") long timeoutMs
    ) {
        String trimmed = orchestratorBaseUrl != null ? orchestratorBaseUrl.trim() : "http://localhost:8082";
        String normalized = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        URI baseUri = URI.create(normalized);
        String scheme = baseUri.getScheme() != null ? baseUri.getScheme().toLowerCase(Locale.ROOT) : "";
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || baseUri.getHost() == null || baseUri.getHost().isBlank()) {
            throw new IllegalArgumentException("orynx.orchestrator.base-url must be a valid http/https URL");
        }
        this.orchestratorBaseUrl = normalized;
        long boundedTimeout = Math.max(200L, Math.min(10_000L, timeoutMs));
        this.requestTimeout = Duration.ofMillis(boundedTimeout);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.requestTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public boolean ownsWorkflow(Long userId, Long workflowId, String bearerToken) {
        if (userId == null || workflowId == null || workflowId <= 0 || bearerToken == null || bearerToken.isBlank()) {
            return false;
        }
        return checkStatus200(orchestratorBaseUrl + "/api/v1/workflows/" + workflowId, bearerToken);
    }

    @Override
    public boolean ownsExecution(Long userId, Long executionId, Long workflowId, String bearerToken) {
        if (userId == null || executionId == null || executionId <= 0 || bearerToken == null || bearerToken.isBlank()) {
            return false;
        }
        if (workflowId != null && workflowId > 0) {
            return checkStatus200(
                    orchestratorBaseUrl + "/api/v1/workflows/" + workflowId + "/executions/" + executionId,
                    bearerToken
            );
        }
        return checkStatus200(orchestratorBaseUrl + "/api/v1/executions/" + executionId, bearerToken);
    }

    @Override
    public boolean ownsAgent(Long userId, String agentKey, boolean requireActive, String bearerToken) {
        if (userId == null || agentKey == null || agentKey.isBlank() || bearerToken == null || bearerToken.isBlank()) {
            return false;
        }
        try {
            String encodedKey = URLEncoder.encode(agentKey.trim(), StandardCharsets.UTF_8);
            URI uri = URI.create(orchestratorBaseUrl + "/api/v1/agents/" + encodedKey);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + bearerToken.trim())
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return false;
            }
            if (!requireActive) {
                return true;
            }
            if (response.body() == null || response.body().isBlank()) {
                return false;
            }
            JsonNode root = objectMapper.readTree(response.body());
            return "ACTIVE".equalsIgnoreCase(root.path("status").asText(""));
        } catch (Exception ex) {
            log.warn("Agent ownership check failed (fail-closed) for agentKey={}, userId={}: {}",
                    agentKey, userId, ex.getMessage());
            return false;
        }
    }

    private boolean checkStatus200(String url, String bearerToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .GET()
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + bearerToken.trim())
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (Exception ex) {
            log.warn("Orchestrator ownership verification failed (fail-closed) for url={}: {}", url, ex.getMessage());
            return false;
        }
    }
}
