package com.orynx.execution.http;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticated internal HTTP client calling orchestrator-service's
 * {@code POST /api/v1/internal/http-governance/authorize} using {@code X-Service-Auth} + {@code X-User-Id}.
 * Fails closed on missing token, unavailable orchestrator, timeout, malformed response, or any non-200 status.
 * Never transmits plaintext secret values or Authorization headers.
 */
@Component
@Slf4j
public class OrchestratorHttpGovernanceClient implements HttpGovernanceClient {

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private static final String AUTHORIZE_PATH = "/api/v1/internal/http-governance/authorize";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final String orchestratorBaseUrl;
    private final String internalServiceAuthToken;
    private final int timeoutMs;
    private boolean strictBaseUrlRequired = false;
    private HttpExecutor httpExecutor;

    @Autowired
    public OrchestratorHttpGovernanceClient(
            @Value("${orynx.orchestrator.base-url:http://localhost:8082}") String orchestratorBaseUrl,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken,
            HttpExecutionProperties properties
    ) {
        this.orchestratorBaseUrl = orchestratorBaseUrl != null
                ? orchestratorBaseUrl.trim().replaceAll("/+$", "")
                : "";
        this.internalServiceAuthToken = internalServiceAuthToken != null
                ? internalServiceAuthToken.trim()
                : "";
        int configuredTimeout = properties != null ? properties.getGovernanceTimeoutMs() : 5_000;
        this.timeoutMs = Math.max(500, Math.min(configuredTimeout, 30_000));
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(this.timeoutMs, 5_000)))
                .build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Autowired(required = false)
    void applyEnvironment(Environment env) {
        if (env == null) {
            return;
        }
        this.strictBaseUrlRequired = Arrays.stream(env.getActiveProfiles())
                .filter(Objects::nonNull)
                .map(p -> p.trim().toLowerCase(Locale.ROOT))
                .anyMatch(p -> p.equals("prod") || p.equals("production") || p.equals("staging"));
    }

    void setStrictBaseUrlRequired(boolean strictBaseUrlRequired) {
        this.strictBaseUrlRequired = strictBaseUrlRequired;
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public GovernanceDecision authorize(GovernanceRequest request) {
        if (request == null || request.userId() == null || request.userId() <= 0) {
            return denied("DENY_INVALID_CONTEXT", "Missing authenticated principal context");
        }
        if (orchestratorBaseUrl.isBlank() || (strictBaseUrlRequired && orchestratorBaseUrl.contains("localhost"))) {
            return unavailable("GOVERNANCE_URL_UNCONFIGURED",
                    "Orchestrator base URL is missing or invalid for this environment; refusing governed HTTP_CALL");
        }
        if (internalServiceAuthToken.isBlank()) {
            return unavailable("GOVERNANCE_AUTH_UNCONFIGURED",
                    "Internal service auth token is not configured; refusing governed HTTP_CALL");
        }

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("orgKey", request.orgKey());
            payload.put("missionId", request.missionId());
            payload.put("workflowId", request.workflowId());
            payload.put("executionId", request.executionId());
            payload.put("taskKey", request.taskKey());
            payload.put("expectedGeneration", request.expectedGeneration());
            payload.put("approvalWaitId", request.approvalWaitId());
            payload.put("method", request.method());
            payload.put("url", request.url());
            payload.put("body", request.bodyTemplate());
            payload.put("secretRefs", request.secretRefs());

            String json = MAPPER.writeValueAsString(payload);
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(orchestratorBaseUrl + AUTHORIZE_PATH))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header("X-Service-Auth", internalServiceAuthToken)
                    .header("X-User-Id", String.valueOf(request.userId()))
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpExecutor.send(httpReq);
            int status = response.statusCode();
            Map<String, Object> body = parseMap(response.body());
            String decision = stringVal(body, "decision", "UNKNOWN");
            String reason = stringVal(body, "reason", "Governance rejected request");
            String actionHash = stringVal(body, "actionHash", null);
            Long policyVersion = longVal(body, "policyVersion");
            Long consumedWaitId = longVal(body, "consumedWaitId");
            String safeSummary = stringVal(body, "safeSummary", null);

            if (status == 202 && Boolean.TRUE.equals(body.get("approvalRequired"))) {
                return new GovernanceDecision(false, true, false, "APPROVAL_REQUIRED",
                        reason, actionHash, policyVersion, null, safeSummary);
            }
            if (status == 200 && Boolean.TRUE.equals(body.get("authorized"))
                    && actionHash != null && !actionHash.isBlank()) {
                return new GovernanceDecision(true, false, false, decision,
                        "OK", actionHash, policyVersion, consumedWaitId, safeSummary);
            }
            if (status >= 500) {
                return unavailable(decision, "Governance service unavailable (" + status + ")");
            }
            return denied(decision, reason);
        } catch (Exception ex) {
            log.warn("HTTP governance RPC failed closed: type={}", ex.getClass().getSimpleName());
            return unavailable("GOVERNANCE_RPC_FAILED", "Governance authorization service unreachable");
        }
    }

    private static GovernanceDecision denied(String decision, String reason) {
        return new GovernanceDecision(false, false, false, decision, reason, null, null, null, null);
    }

    private static GovernanceDecision unavailable(String decision, String reason) {
        return new GovernanceDecision(false, false, true, decision, reason, null, null, null, null);
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static String stringVal(Map<String, Object> map, String key, String fallback) {
        Object v = map.get(key);
        return v != null ? String.valueOf(v) : fallback;
    }

    private static Long longVal(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }
}
