package com.orynx.orchestrator.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP client for {@code memory-service}'s {@code POST /api/v1/memory/internal/snapshots}
 * endpoint. Enabled via {@code orynx.memory.service.enabled=true} and fail-closed by default
 * ({@code orynx.memory.service.fail-open=false}) so workflow dispatch never silently proceeds
 * with missing memory when memory-service is unreachable or returns an error.
 */
@Service
@Slf4j
public class MemoryServiceClient {

    public static final String SERVICE_AUTH_HEADER = "X-Service-Auth";
    public static final String SNAPSHOT_PATH = "/api/v1/memory/internal/snapshots";
    public static final String INTERNAL_ENTRIES_PATH = "/api/v1/memory/internal/entries";
    public static final String INTERNAL_SEMANTIC_SEARCH_PATH = "/api/v1/memory/internal/search/semantic";

    private final boolean enabled;
    private final boolean failOpen;
    private final String baseUrl;
    private final Duration timeout;
    private final String serviceAuthToken;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public MemoryServiceClient(
            @Value("${orynx.memory.service.enabled:false}") boolean enabled,
            @Value("${orynx.memory.service.fail-open:false}") boolean failOpen,
            @Value("${orynx.memory.service.base-url:http://localhost:8086}") String baseUrl,
            @Value("${orynx.memory.service.timeout-ms:2000}") long timeoutMs,
            @Value("${orynx.internal.service-auth-token:}") String serviceAuthToken
    ) {
        String trimmed = baseUrl != null ? baseUrl.trim() : "http://localhost:8086";
        String normalized = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        URI uri = URI.create(normalized);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("orynx.memory.service.base-url must be a valid http/https URL");
        }
        this.enabled = enabled;
        this.failOpen = failOpen;
        this.baseUrl = normalized;
        long boundedTimeout = Math.max(200L, Math.min(10_000L, timeoutMs));
        this.timeout = Duration.ofMillis(boundedTimeout);
        this.serviceAuthToken = serviceAuthToken != null ? serviceAuthToken.trim() : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public OrganizationalMemoryService.ExecutionMemoryBundle fetchExecutionMemoryBundle(
            Long userId,
            Long workflowId,
            Long executionId,
            Collection<String> agentKeys
    ) {
        if (userId == null || workflowId == null) {
            return new OrganizationalMemoryService.ExecutionMemoryBundle(null, null);
        }
        if (serviceAuthToken.isEmpty()) {
            return handleFailure("orynx.internal.service-auth-token is not configured for memory-service snapshot call", null);
        }

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userId", userId);
            payload.put("workflowId", workflowId);
            if (executionId != null && executionId > 0) {
                payload.put("executionId", executionId);
            }
            if (agentKeys != null && !agentKeys.isEmpty()) {
                List<String> sanitizedAgentKeys = agentKeys.stream()
                        .filter(k -> k != null && !k.isBlank())
                        .map(String::trim)
                        .distinct()
                        .toList();
                if (!sanitizedAgentKeys.isEmpty()) {
                    payload.put("agentKeys", sanitizedAgentKeys);
                }
            }
            String body = objectMapper.writeValueAsString(payload);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(baseUrl + SNAPSHOT_PATH))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(SERVICE_AUTH_HEADER, serviceAuthToken);

            // Forward user Bearer token only when invoked within a matching authenticated user request;
            // background executions (schedules, webhooks, retries, resumes) or mismatched contexts omit it.
            Long contextUserId = UserContext.getUserId();
            String userToken = UserContext.getBearerToken();
            if (contextUserId != null && contextUserId.equals(userId) && userToken != null && !userToken.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + userToken.trim());
            }

            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return handleFailure(
                        "memory-service snapshot call returned HTTP " + response.statusCode()
                                + " for workflowId=" + workflowId + ", executionId=" + executionId,
                        null
                );
            }
            String respBody = response.body();
            if (respBody == null || respBody.isBlank()) {
                return handleFailure("memory-service returned empty snapshot response body", null);
            }
            JsonNode root = objectMapper.readTree(respBody);
            if (!root.isObject()) {
                return handleFailure("memory-service returned non-object snapshot payload", null);
            }

            Map<String, Object> memory = null;
            JsonNode memNode = root.get("memory");
            if (memNode != null && !memNode.isNull()) {
                if (!memNode.isObject()) {
                    return handleFailure("memory-service returned malformed 'memory' field", null);
                }
                Map<String, Object> parsedMem = objectMapper.convertValue(memNode, new TypeReference<>() {});
                if (!parsedMem.isEmpty()) {
                    memory = parsedMem;
                }
            }

            Map<String, Map<String, Object>> agentMemories = null;
            JsonNode agentNode = root.get("agentMemories");
            if (agentNode != null && !agentNode.isNull()) {
                if (!agentNode.isObject()) {
                    return handleFailure("memory-service returned malformed 'agentMemories' field", null);
                }
                Map<String, Map<String, Object>> parsedAgents = objectMapper.convertValue(agentNode, new TypeReference<>() {});
                if (!parsedAgents.isEmpty()) {
                    agentMemories = parsedAgents;
                }
            }

            return new OrganizationalMemoryService.ExecutionMemoryBundle(memory, agentMemories);
        } catch (MemoryServiceUnavailableException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return handleFailure(
                    "memory-service snapshot request interrupted for workflowId=" + workflowId
                            + ", executionId=" + executionId + ": " + ex.getMessage(),
                    ex
            );
        } catch (Exception ex) {
            return handleFailure(
                    "memory-service snapshot request failed for workflowId=" + workflowId
                            + ", executionId=" + executionId + ": " + ex.getMessage(),
                    ex
            );
        }
    }

    public void upsertInternal(Long userId, UpsertMemoryRequest request) {
        if (userId == null || userId <= 0 || request == null) {
            throw new MemoryValidationException("Valid userId and request are required for internal memory upsert");
        }
        if (serviceAuthToken.isEmpty()) {
            throw new MemoryServiceUnavailableException("orynx.internal.service-auth-token is not configured for memory-service upsert call");
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userId", userId);
            payload.put("scope", request.getScope() != null ? request.getScope().name() : null);
            payload.put("scopeKey", request.getScopeKey());
            payload.put("memoryKey", request.getMemoryKey());
            payload.put("value", request.getValue());
            if (request.getTags() != null) {
                payload.put("tags", request.getTags());
            }
            if (request.getSourceAgentKey() != null) {
                payload.put("sourceAgentKey", request.getSourceAgentKey());
            }
            if (request.getSourceExecutionId() != null) {
                payload.put("sourceExecutionId", request.getSourceExecutionId());
            }
            if (request.getTtlSeconds() != null) {
                payload.put("ttlSeconds", request.getTtlSeconds());
            }
            if (request.getExpiresAt() != null) {
                payload.put("expiresAt", request.getExpiresAt());
            }
            if (request.getExpectedVersion() != null) {
                payload.put("expectedVersion", request.getExpectedVersion());
            }

            String body = objectMapper.writeValueAsString(payload);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(baseUrl + INTERNAL_ENTRIES_PATH))
                    .PUT(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(SERVICE_AUTH_HEADER, serviceAuthToken);

            Long contextUserId = UserContext.getUserId();
            String userToken = UserContext.getBearerToken();
            if (contextUserId != null && contextUserId.equals(userId) && userToken != null && !userToken.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + userToken.trim());
            }

            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 200 || status == 201) {
                return;
            }
            if (status == 400) {
                throw new MemoryValidationException("memory-service rejected internal upsert (HTTP 400)");
            }
            if (status == 409) {
                throw new MemoryConflictException("memory-service reported conflict on internal upsert (HTTP 409)");
            }
            throw new MemoryServiceUnavailableException("memory-service internal upsert returned HTTP " + status);
        } catch (MemoryValidationException | MemoryConflictException | MemoryServiceUnavailableException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MemoryServiceUnavailableException("memory-service internal upsert interrupted: " + ex.getMessage(), ex);
        } catch (Exception ex) {
            throw new MemoryServiceUnavailableException("memory-service internal upsert failed: " + ex.getMessage(), ex);
        }
    }

    public List<com.orynx.orchestrator.ai.kernel.SemanticMemoryContextHelper.RetrievedMemorySnippet> searchSemantic(
            Long userId,
            Long orgRefId,
            String query,
            int topK,
            double minScore,
            boolean hybridRanking
    ) {
        if (userId == null || userId <= 0) {
            throw new com.orynx.orchestrator.common.exception.UnauthorizedException(
                    "Valid authenticated userId is required for semantic memory search");
        }
        if (query == null || query.isBlank()) {
            return List.of();
        }
        if (serviceAuthToken.isEmpty()) {
            throw new MemoryServiceUnavailableException(
                    "orynx.internal.service-auth-token is not configured for semantic memory search");
        }
        try {
            Map<String, Object> search = new LinkedHashMap<>();
            search.put("query", query.trim());
            if (orgRefId != null) {
                search.put("orgRefId", orgRefId);
            }
            search.put("topK", Math.max(1, Math.min(topK, 50)));
            search.put("minScore", Math.max(-1.0, Math.min(minScore, 1.0)));
            search.put("hybridRanking", hybridRanking);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("userId", userId);
            payload.put("search", search);

            String body = objectMapper.writeValueAsString(payload);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(baseUrl + INTERNAL_SEMANTIC_SEARCH_PATH))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(SERVICE_AUTH_HEADER, serviceAuthToken);

            Long contextUserId = UserContext.getUserId();
            String userToken = UserContext.getBearerToken();
            if (contextUserId != null && contextUserId.equals(userId) && userToken != null && !userToken.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + userToken.trim());
            }

            HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new com.orynx.orchestrator.common.exception.UnauthorizedException(
                        "Semantic memory search authorization rejected (HTTP " + status + ")");
            }
            if (status != 200) {
                throw new MemoryServiceUnavailableException(
                        "memory-service semantic search returned HTTP " + status);
            }
            String respBody = response.body();
            if (respBody == null || respBody.isBlank()) {
                throw new MemoryServiceUnavailableException("memory-service returned empty semantic search response");
            }
            JsonNode results = objectMapper.readTree(respBody).path("results");
            if (!results.isArray()) {
                return List.of();
            }
            List<com.orynx.orchestrator.ai.kernel.SemanticMemoryContextHelper.RetrievedMemorySnippet> snippets =
                    new java.util.ArrayList<>(results.size());
            for (JsonNode item : results) {
                long memoryId = item.path("memoryId").asLong(-1L);
                if (memoryId <= 0) {
                    continue;
                }
                String scope = item.path("scope").asText("ORG");
                String memoryKey = item.path("memoryKey").asText("");
                String sourceAgentKey = item.path("sourceAgentKey").isTextual()
                        ? item.path("sourceAgentKey").asText() : null;
                double score = item.path("finalScore").isNumber()
                        ? item.path("finalScore").asDouble() : item.path("vectorScore").asDouble(0.0);
                JsonNode valNode = item.path("value");
                String content = valNode.isMissingNode() || valNode.isNull() ? "" : objectMapper.writeValueAsString(valNode);
                snippets.add(new com.orynx.orchestrator.ai.kernel.SemanticMemoryContextHelper.RetrievedMemorySnippet(
                        memoryId, scope, memoryKey, sourceAgentKey, score, content));
            }
            return snippets;
        } catch (com.orynx.orchestrator.common.exception.UnauthorizedException | MemoryServiceUnavailableException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MemoryServiceUnavailableException("memory-service semantic search interrupted", ex);
        } catch (Exception ex) {
            throw new MemoryServiceUnavailableException(
                    "memory-service semantic search failed: " + ex.getClass().getSimpleName(), ex);
        }
    }

    private OrganizationalMemoryService.ExecutionMemoryBundle handleFailure(String message, Throwable cause) {
        if (failOpen) {
            log.warn("MemoryServiceClient fail-open enabled; continuing without snapshot: {}", message);
            return new OrganizationalMemoryService.ExecutionMemoryBundle(null, null);
        }
        log.error("MemoryServiceClient fail-closed error: {}", message);
        throw cause != null
                ? new MemoryServiceUnavailableException(message, cause)
                : new MemoryServiceUnavailableException(message);
    }
}
