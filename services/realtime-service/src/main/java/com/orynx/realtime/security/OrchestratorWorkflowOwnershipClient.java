package com.orynx.realtime.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Delegates workflow-ownership verification to {@code orchestrator-service}
 * ({@code GET /api/v1/workflows/{workflowId}} with the caller's validated Bearer JWT).
 * Fails closed on 401/403/404/5xx or network/timeout errors so realtime-service never
 * requires direct database coupling to orchestrator tables.
 */
@Service
@Slf4j
public class OrchestratorWorkflowOwnershipClient implements WorkflowOwnershipVerifier {

    private final String orchestratorBaseUrl;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public OrchestratorWorkflowOwnershipClient(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.orchestrator.ownership-timeout-ms:2000}") long timeoutMs
    ) {
        String trimmed = orchestratorBaseUrl != null ? orchestratorBaseUrl.trim() : "http://localhost:8082";
        String normalized = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        URI baseUri = URI.create(normalized);
        String scheme = baseUri.getScheme() != null ? baseUri.getScheme().toLowerCase(java.util.Locale.ROOT) : "";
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
    public boolean ownsWorkflow(Long workflowId, Long userId, String bearerToken) {
        if (workflowId == null || workflowId <= 0 || userId == null
                || bearerToken == null || bearerToken.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(orchestratorBaseUrl + "/api/v1/workflows/" + workflowId);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer " + bearerToken.trim())
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (Exception ex) {
            log.warn("Workflow ownership verification failed (fail-closed) for workflowId={}, userId={}: {}",
                    workflowId, userId, ex.getMessage());
            return false;
        }
    }
}
