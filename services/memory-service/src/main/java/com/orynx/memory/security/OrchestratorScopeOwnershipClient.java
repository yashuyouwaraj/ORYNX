package com.orynx.memory.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
 * Uses the caller's Bearer JWT against user-facing endpoints when present, or falls back to
 * {@code X-Service-Auth} + {@code X-User-Id} against {@code /api/v1/internal/ownership/**}
 * for background internal snapshot callers. Fails closed on missing credentials, non-200
 * responses, timeouts, or network errors.
 */
@Service
@Slf4j
public class OrchestratorScopeOwnershipClient implements ScopeOwnershipVerifier {

    private final String orchestratorBaseUrl;
    private final Duration requestTimeout;
    private final String internalServiceAuthToken;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OrchestratorScopeOwnershipClient(String orchestratorBaseUrl, long timeoutMs) {
        this(orchestratorBaseUrl, timeoutMs, "");
    }

    @Autowired
    public OrchestratorScopeOwnershipClient(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.orchestrator.ownership-timeout-ms:2000}") long timeoutMs,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken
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
        this.internalServiceAuthToken = internalServiceAuthToken != null ? internalServiceAuthToken.trim() : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.requestTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public boolean ownsWorkflow(Long userId, Long workflowId, String bearerToken) {
        if (userId == null || userId <= 0 || workflowId == null || workflowId <= 0) {
            return false;
        }
        if (hasText(bearerToken)) {
            return checkStatus200WithBearer(orchestratorBaseUrl + "/api/v1/workflows/" + workflowId, bearerToken);
        }
        if (hasText(internalServiceAuthToken)) {
            return checkStatus200WithServiceAuth(
                    orchestratorBaseUrl + "/api/v1/internal/ownership/workflows/" + workflowId, userId);
        }
        return false;
    }

    @Override
    public boolean ownsExecution(Long userId, Long executionId, Long workflowId, String bearerToken) {
        if (userId == null || userId <= 0 || executionId == null || executionId <= 0) {
            return false;
        }
        if (hasText(bearerToken)) {
            String url = (workflowId != null && workflowId > 0)
                    ? orchestratorBaseUrl + "/api/v1/workflows/" + workflowId + "/executions/" + executionId
                    : orchestratorBaseUrl + "/api/v1/executions/" + executionId;
            return checkStatus200WithBearer(url, bearerToken);
        }
        if (hasText(internalServiceAuthToken)) {
            String url = orchestratorBaseUrl + "/api/v1/internal/ownership/executions/" + executionId
                    + (workflowId != null && workflowId > 0 ? "?workflowId=" + workflowId : "");
            return checkStatus200WithServiceAuth(url, userId);
        }
        return false;
    }

    @Override
    public boolean ownsAgent(Long userId, String agentKey, boolean requireActive, String bearerToken) {
        if (userId == null || userId <= 0 || !hasText(agentKey)) {
            return false;
        }
        String encodedKey = URLEncoder.encode(agentKey.trim(), StandardCharsets.UTF_8);
        if (hasText(bearerToken)) {
            return checkAgentWithBearer(
                    orchestratorBaseUrl + "/api/v1/agents/by-key/" + encodedKey, requireActive, bearerToken, userId, agentKey);
        }
        if (hasText(internalServiceAuthToken)) {
            return checkStatus200WithServiceAuth(
                    orchestratorBaseUrl + "/api/v1/internal/ownership/agents/" + encodedKey + "?requireActive=" + requireActive,
                    userId
            );
        }
        return false;
    }

    @Override
    public Long resolveWorkflowOrgRefId(Long userId, Long workflowId, String bearerToken) {
        if (userId == null || userId <= 0 || workflowId == null || workflowId <= 0) {
            return null;
        }
        String url = hasText(bearerToken)
                ? orchestratorBaseUrl + "/api/v1/workflows/" + workflowId
                : orchestratorBaseUrl + "/api/v1/internal/ownership/workflows/" + workflowId;
        return fetchOrgRefId(url, userId, hasText(bearerToken) ? bearerToken : null);
    }

    @Override
    public Long resolveExecutionOrgRefId(Long userId, Long executionId, Long workflowId, String bearerToken) {
        if (userId == null || userId <= 0 || executionId == null || executionId <= 0) {
            return null;
        }
        String url;
        if (hasText(internalServiceAuthToken)) {
            url = orchestratorBaseUrl + "/api/v1/internal/ownership/executions/" + executionId
                    + (workflowId != null && workflowId > 0 ? "?workflowId=" + workflowId : "");
            return fetchOrgRefId(url, userId, null);
        }
        return null;
    }

    @Override
    public Long resolveAuthorizedOrgRefId(Long userId, String orgKey, Long assertedOrgRefId, String bearerToken) {
        if (userId == null || userId <= 0) {
            throw new com.orynx.memory.exception.UnauthorizedException("Authenticated userId required");
        }
        if (!hasText(internalServiceAuthToken)) {
            if (hasText(orgKey) || assertedOrgRefId != null) {
                throw new com.orynx.memory.exception.UnauthorizedException(
                        "Cannot verify organization ownership without internal service auth");
            }
            return null;
        }
        StringBuilder qs = new StringBuilder();
        if (hasText(orgKey)) {
            qs.append("?orgKey=").append(URLEncoder.encode(orgKey.trim(), StandardCharsets.UTF_8));
        }
        if (assertedOrgRefId != null) {
            qs.append(qs.isEmpty() ? "?" : "&").append("orgRefId=").append(assertedOrgRefId);
        }
        String url = orchestratorBaseUrl + "/api/v1/internal/ownership/orgs/resolve" + qs;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .GET()
                    .timeout(requestTimeout)
                    .header(MemoryAuthFilter.SERVICE_AUTH_HEADER, internalServiceAuthToken)
                    .header("X-User-Id", String.valueOf(userId))
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new com.orynx.memory.exception.UnauthorizedException(
                        "Organization context rejected (HTTP " + resp.statusCode() + ")");
            }
            if (resp.body() == null || resp.body().isBlank()) {
                return null;
            }
            JsonNode node = objectMapper.readTree(resp.body()).path("orgRefId");
            return node.isNumber() ? node.asLong() : null;
        } catch (com.orynx.memory.exception.UnauthorizedException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Organization resolution failed (fail-closed) for userId={}: {}", userId, ex.getClass().getSimpleName());
            throw new com.orynx.memory.exception.UnauthorizedException("Organization verification unavailable");
        }
    }

    @Override
    public java.util.Set<Long> filterAuthorizedOrgRefIds(
            Long userId, java.util.Set<Long> orgRefIds, String bearerToken
    ) {
        if (orgRefIds == null || orgRefIds.isEmpty()) {
            return java.util.Set.of();
        }
        if (userId == null || userId <= 0 || !hasText(internalServiceAuthToken)) {
            return java.util.Set.of();
        }
        java.util.Set<Long> requested = new java.util.LinkedHashSet<>();
        for (Long id : orgRefIds) {
            if (id != null && id > 0) {
                requested.add(id);
            }
        }
        if (requested.isEmpty()) {
            return java.util.Set.of();
        }
        try {
            String payload = objectMapper.writeValueAsString(java.util.Map.of("orgRefIds", requested));
            String url = orchestratorBaseUrl + "/api/v1/internal/ownership/orgs/authorize-batch";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .timeout(requestTimeout)
                    .header(MemoryAuthFilter.SERVICE_AUTH_HEADER, internalServiceAuthToken)
                    .header("X-User-Id", String.valueOf(userId))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                log.warn("Batch org authorization failed closed (HTTP {}) for userId={}", resp.statusCode(), userId);
                return java.util.Set.of();
            }
            JsonNode arr = objectMapper.readTree(resp.body()).path("authorizedOrgRefIds");
            if (!arr.isArray()) {
                return java.util.Set.of();
            }
            java.util.Set<Long> allowed = new java.util.HashSet<>();
            for (JsonNode item : arr) {
                if (item.isNumber()) {
                    long id = item.asLong();
                    if (requested.contains(id)) {
                        allowed.add(id);
                    }
                }
            }
            return allowed;
        } catch (Exception ex) {
            log.warn("Batch org authorization error (fail-closed) for userId={}: {}",
                    userId, ex.getClass().getSimpleName());
            return java.util.Set.of();
        }
    }

    private Long fetchOrgRefId(String url, Long userId, String bearerToken) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .GET()
                    .timeout(requestTimeout)
                    .header("Accept", "application/json");
            if (hasText(bearerToken)) {
                b.header("Authorization", "Bearer " + bearerToken.trim());
            } else if (hasText(internalServiceAuthToken)) {
                b.header(MemoryAuthFilter.SERVICE_AUTH_HEADER, internalServiceAuthToken)
                        .header("X-User-Id", String.valueOf(userId));
            } else {
                return null;
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return null;
            }
            JsonNode node = objectMapper.readTree(resp.body()).path("orgRefId");
            return node.isNumber() ? node.asLong() : null;
        } catch (Exception ex) {
            log.debug("Could not resolve orgRefId for url={}: {}", url, ex.getClass().getSimpleName());
            return null;
        }
    }

    private boolean checkAgentWithBearer(String url, boolean requireActive, String bearerToken, Long userId, String agentKey) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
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

    private boolean checkStatus200WithBearer(String url, String bearerToken) {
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

    private boolean checkStatus200WithServiceAuth(String url, Long userId) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .GET()
                    .timeout(requestTimeout)
                    .header(MemoryAuthFilter.SERVICE_AUTH_HEADER, internalServiceAuthToken)
                    .header("X-User-Id", String.valueOf(userId))
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (Exception ex) {
            log.warn("Internal orchestrator ownership verification failed (fail-closed) for url={}: {}", url, ex.getMessage());
            return false;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
