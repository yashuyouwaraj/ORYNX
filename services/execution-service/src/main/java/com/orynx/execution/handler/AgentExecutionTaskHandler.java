package com.orynx.execution.handler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Real autonomous AI agent task handler integrated with the existing execution-service
 * DAG lifecycle, agent profile/capability allowlist, mission memory isolation,
 * secret redaction, HITL approval pause, and strict JSON output validation.
 */
@Component
@Slf4j
public class AgentExecutionTaskHandler implements TaskHandler {

    public static final String TASK_TYPE = "AGENT_EXECUTION";
    private static final int MAX_PROMPT_CHARS = 16_000;
    private static final long MIN_TIMEOUT_MS = 1_000L;
    private static final long MAX_TIMEOUT_MS = 60_000L;
    private static final int MIN_TOKENS = 128;
    private static final int MAX_ALLOWED_TOKENS = 4096;
    private static final int DEFAULT_MAX_TOKENS = 1024;
    private static final int DEFAULT_TIMEOUT_MS = 30_000;
    private static final String DEFAULT_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b";
    private static final int CIRCUIT_BREAKER_THRESHOLD = 5;
    private static final long CIRCUIT_BREAKER_COOLDOWN_MS = 30_000L;

    private static final Pattern PEM_REDACT_PATTERN = Pattern.compile(
            "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----"
    );
    private static final Pattern SECRET_REDACT_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+[A-Za-z0-9._\\-+/=]+|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?:api[_-]?key|password|secret|token|client[_-]?secret)\\s*[:=]\\s*\\S+)"
    );
    private static final Set<String> SENSITIVE_APPROVAL_CATEGORIES = Set.of(
            "EXTERNAL_COMMUNICATION",
            "GITHUB_MUTATION",
            "MICROSOFT_FILE_MUTATION",
            "FINANCIAL_OPERATION",
            "PRODUCTION_DEPLOYMENT",
            "DESTRUCTIVE_OPERATION"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @FunctionalInterface
    public interface ModelInvoker {
        ModelResponse invoke(String apiUrl, String apiKey, String model, String prompt, long timeoutMs) throws Exception;
    }

    public record ModelResponse(int statusCode, String body) {}

    private final String apiUrl;
    private final String apiKey;
    private final String defaultModel;
    private final int maxTokens;
    private final boolean enableThinking;
    private final long defaultTimeoutMs;
    private final ModelInvoker modelInvoker;
    private final AtomicInteger consecutiveTransientFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntilMs = new AtomicLong(0L);

    @Autowired
    public AgentExecutionTaskHandler(
            @Value("${nvidia.api.url:https://integrate.api.nvidia.com/v1/chat/completions}") String apiUrl,
            @Value("${nvidia.api.key:}") String apiKey,
            @Value("${orynx.agent.default-model:" + DEFAULT_MODEL + "}") String defaultModel,
            @Value("${orynx.agent.max-tokens:" + DEFAULT_MAX_TOKENS + "}") int maxTokens,
            @Value("${orynx.agent.enable-thinking:false}") boolean enableThinking,
            @Value("${orynx.agent.default-timeout-ms:" + DEFAULT_TIMEOUT_MS + "}") long defaultTimeoutMs
    ) {
        this.apiUrl = apiUrl != null ? apiUrl.trim() : "";
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.defaultModel = (defaultModel != null && !defaultModel.isBlank()) ? defaultModel.trim() : DEFAULT_MODEL;
        this.maxTokens = clampTokens(maxTokens);
        this.enableThinking = enableThinking;
        this.defaultTimeoutMs = clampTimeout(defaultTimeoutMs);
        this.modelInvoker = defaultHttpInvoker(this.maxTokens, this.enableThinking);
    }

    public AgentExecutionTaskHandler(String apiUrl, String apiKey, String defaultModel, ModelInvoker modelInvoker) {
        this.apiUrl = apiUrl != null ? apiUrl.trim() : "";
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.defaultModel = (defaultModel != null && !defaultModel.isBlank()) ? defaultModel.trim() : DEFAULT_MODEL;
        this.maxTokens = DEFAULT_MAX_TOKENS;
        this.enableThinking = false;
        this.defaultTimeoutMs = DEFAULT_TIMEOUT_MS;
        this.modelInvoker = modelInvoker != null ? modelInvoker : defaultHttpInvoker(this.maxTokens, this.enableThinking);
    }

    @Override
    public String getTaskType() {
        return TASK_TYPE;
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        if (context == null) {
            return TaskHandlerResult.nonRetryableFailed("TaskHandlerContext is required");
        }
        if (context.isCancelled()) {
            return TaskHandlerResult.nonRetryableFailed("Task execution cancelled");
        }
        if (context.getUserId() == null || context.getUserId() <= 0) {
            return TaskHandlerResult.nonRetryableFailed("Valid tenant userId is required for AGENT_EXECUTION");
        }

        String agentKey = context.getAgentKey();
        if (agentKey == null || agentKey.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("AGENT_EXECUTION requires an assigned agentKey");
        }

        Map<String, Object> profile = context.getAgentProfile() != null ? context.getAgentProfile() : Map.of();
        if (profile.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("Unknown or unresolved agent profile for agentKey='" + agentKey + "'");
        }

        String agentStatus = stringValue(profile.get("status"), "ACTIVE").toUpperCase(Locale.ROOT);
        if ("DISABLED".equals(agentStatus)) {
            return TaskHandlerResult.nonRetryableFailed("Agent '" + agentKey + "' is DISABLED");
        }

        // Enforce tenant ownership if agentProfile carries userId
        if (profile.containsKey("userId") && profile.get("userId") != null) {
            String profileUser = String.valueOf(profile.get("userId"));
            if (!profileUser.equals(String.valueOf(context.getUserId()))) {
                return TaskHandlerResult.nonRetryableFailed("Cross-tenant agent execution denied for agentKey='" + agentKey + "'");
            }
        }

        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();

        // Enforce capability allowlist (agent cannot invent capabilities)
        List<String> requiredCaps = readStringList(cfg.get("requiredCapabilities"));
        if (!requiredCaps.isEmpty()) {
            Set<String> allowedCaps = new HashSet<>(readStringList(profile.get("allowedCapabilities")));
            List<String> missing = requiredCaps.stream().filter(c -> !allowedCaps.contains(c)).toList();
            if (!missing.isEmpty()) {
                return TaskHandlerResult.nonRetryableFailed(
                        "Agent '" + agentKey + "' lacks required capability: " + String.join(", ", missing)
                );
            }
        }

        // Enforce HITL approval gate for sensitive operations (agents cannot self-approve)
        String approvalCategory = stringValue(cfg.get("approvalCategory"), "").toUpperCase(Locale.ROOT);
        boolean requiresApproval = Boolean.TRUE.equals(cfg.get("requiresApproval"))
                || SENSITIVE_APPROVAL_CATEGORIES.contains(approvalCategory);
        boolean approvalVerified = Boolean.TRUE.equals(cfg.get("approvalVerified"));
        if (requiresApproval && !approvalVerified) {
            String promptText = "Human approval required before agent '" + agentKey + "' executes '"
                    + stringValue(context.getTaskName(), context.getTaskKey()) + "'"
                    + (!approvalCategory.isBlank() ? " (" + approvalCategory + ")" : "");
            return TaskHandlerResult.pauseForHumanWait(
                    WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                            .taskKey(context.getTaskKey())
                            .waitType("APPROVAL")
                            .prompt(promptText)
                            .timeoutSeconds(300L)
                            .build()
            );
        }

        // Never fabricate successful output when model credentials are absent
        if (apiKey.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("Model provider credentials not configured for AGENT_EXECUTION");
        }

        String role = stringValue(profile.get("role"), "EXECUTOR");
        String model = stringValue(cfg.get("model"), defaultModel);
        List<String> acceptanceCriteria = readStringList(cfg.get("acceptanceCriteria"));
        long timeoutMs = context.getTimeoutMs() > 0 ? clampTimeout(context.getTimeoutMs()) : defaultTimeoutMs;

        long nowMs = System.currentTimeMillis();
        if (nowMs < circuitOpenUntilMs.get()) {
            return TaskHandlerResult.failed("Model provider circuit breaker is open");
        }

        String prompt = buildBoundedPrompt(context, agentKey, role, cfg, acceptanceCriteria);

        ModelResponse response;
        try {
            response = modelInvoker.invoke(apiUrl, apiKey, model, prompt, timeoutMs);
        } catch (HttpTimeoutException ex) {
            recordTransientFailure();
            return TaskHandlerResult.failed("Model invocation timed out after " + timeoutMs + "ms");
        } catch (Exception ex) {
            recordTransientFailure();
            String msg = ex.getMessage() != null ? redactSecrets(ex.getMessage()) : "unknown error";
            if (msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                return TaskHandlerResult.failed("Model invocation timed out: " + msg);
            }
            return TaskHandlerResult.failed("Model provider failure: " + msg);
        }

        if (response == null) {
            recordTransientFailure();
            return TaskHandlerResult.failed("Model provider returned empty response");
        }
        int status = response.statusCode();
        if (status == 429 || status >= 500) {
            recordTransientFailure();
            return TaskHandlerResult.failed("Model provider transient HTTP " + status);
        }
        if (status < 200 || status >= 300) {
            return TaskHandlerResult.nonRetryableFailed("Model provider rejected request with HTTP " + status);
        }

        resetCircuitBreaker();
        return parseAndValidateModelOutput(response.body(), context.getTaskKey(), agentKey, role, model, acceptanceCriteria);
    }

    private TaskHandlerResult parseAndValidateModelOutput(
            String rawBody,
            String taskKey,
            String agentKey,
            String role,
            String model,
            List<String> acceptanceCriteria
    ) {
        if (rawBody == null || rawBody.isBlank()) {
            return TaskHandlerResult.failed("Model response body is blank");
        }
        try {
            JsonNode root = MAPPER.readTree(rawBody);
            String finishReason = root.path("choices").path(0).path("finish_reason").asText("");
            if ("length".equalsIgnoreCase(finishReason)) {
                return TaskHandlerResult.failed("Model response truncated (finish_reason=length)");
            }
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            if (content.isBlank()) {
                return TaskHandlerResult.failed("Model returned empty message content");
            }
            String json = content.trim()
                    .replaceFirst("(?is)^```(?:json)?\\s*", "")
                    .replaceFirst("(?is)\\s*```$", "");
            Map<String, Object> parsed = MAPPER.readValue(json, MAP_TYPE);

            String claimedStatus = stringValue(parsed.get("status"), "").toUpperCase(Locale.ROOT);
            String summary = redactSecrets(stringValue(parsed.get("summary"), ""));
            if (summary.isBlank()) {
                return TaskHandlerResult.failed("Invalid model output: missing required 'summary'");
            }
            if ("FAILED".equals(claimedStatus) || "REJECTED".equals(claimedStatus)) {
                return TaskHandlerResult.failed("Agent reported task failure/rejection: " + summary);
            }

            // Never trust bare model success claim when acceptance criteria are unsatisfied
            if (!acceptanceCriteria.isEmpty()) {
                Object rawSatisfied = parsed.get("criteriaSatisfied");
                Set<String> satisfied = new HashSet<>(readStringList(rawSatisfied));
                List<String> missing = acceptanceCriteria.stream().filter(c -> !satisfied.contains(c)).toList();
                if (!missing.isEmpty()) {
                    return TaskHandlerResult.failed(
                            "Acceptance criteria not satisfied: " + String.join(", ", missing)
                    );
                }
            }

            Map<String, Object> output = new LinkedHashMap<>();
            output.put("taskKey", taskKey);
            output.put("agentKey", agentKey);
            output.put("role", role);
            output.put("model", model);
            output.put("executionMode", "AUTONOMOUS_AGENT_MODEL");
            output.put("summary", summary);
            if (parsed.containsKey("result")) {
                output.put("result", parsed.get("result"));
            }
            if (!acceptanceCriteria.isEmpty()) {
                output.put("criteriaSatisfied", acceptanceCriteria);
            }
            JsonNode usage = root.path("usage");
            if (!usage.isMissingNode() && !usage.isNull() && usage.isObject()) {
                Map<String, Object> tokenUsage = new LinkedHashMap<>();
                tokenUsage.put("promptTokens", usage.path("prompt_tokens").asInt(0));
                tokenUsage.put("completionTokens", usage.path("completion_tokens").asInt(0));
                tokenUsage.put("totalTokens", usage.path("total_tokens").asInt(0));
                output.put("tokenUsage", tokenUsage);
            }
            return TaskHandlerResult.ok(output);
        } catch (Exception ex) {
            return TaskHandlerResult.failed("Invalid model JSON output: " + redactSecrets(String.valueOf(ex.getMessage())));
        }
    }

    private String buildBoundedPrompt(
            TaskHandlerContext context,
            String agentKey,
            String role,
            Map<String, Object> cfg,
            List<String> acceptanceCriteria
    ) {
        String objective = stringValue(cfg.get("prompt"), stringValue(context.getTaskName(), context.getTaskKey()));
        StringBuilder sb = new StringBuilder();
        sb.append("You are ORYNX agent ").append(agentKey).append(" (role=").append(role).append(").\n");
        sb.append("Task: ").append(objective).append("\n");
        if (!acceptanceCriteria.isEmpty()) {
            sb.append("Acceptance criteria (must list all satisfied in criteriaSatisfied): ")
                    .append(String.join(", ", acceptanceCriteria)).append("\n");
        }
        if (context.getUpstreamOutputs() != null && !context.getUpstreamOutputs().isEmpty()) {
            sb.append("Upstream outputs: ").append(safeJson(context.getUpstreamOutputs())).append("\n");
        }
        if (context.getAgentMemory() != null && !context.getAgentMemory().isEmpty()) {
            sb.append("Agent memory: ").append(safeJson(context.getAgentMemory())).append("\n");
        }
        if (context.getExecutionMemory() != null && !context.getExecutionMemory().isEmpty()) {
            sb.append("Mission context: ").append(safeJson(context.getExecutionMemory())).append("\n");
        }
        sb.append("Respond ONLY with a valid JSON object matching this exact schema (criteriaSatisfied MUST be a JSON array of exact criterion name strings): {\"status\":\"COMPLETED|FAILED\",\"summary\":\"...\",\"result\":{},\"criteriaSatisfied\":[\"criterion_name\"]}");
        String redacted = redactSecrets(sb.toString());
        return redacted.length() <= MAX_PROMPT_CHARS ? redacted : redacted.substring(0, MAX_PROMPT_CHARS);
    }

    public static String redactSecrets(String input) {
        if (input == null) return "";
        String scrubbed = PEM_REDACT_PATTERN.matcher(input).replaceAll("[REDACTED_PRIVATE_KEY]");
        return SECRET_REDACT_PATTERN.matcher(scrubbed).replaceAll("[REDACTED]");
    }

    private static String safeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private void recordTransientFailure() {
        if (consecutiveTransientFailures.incrementAndGet() >= CIRCUIT_BREAKER_THRESHOLD) {
            circuitOpenUntilMs.set(System.currentTimeMillis() + CIRCUIT_BREAKER_COOLDOWN_MS);
        }
    }

    private void resetCircuitBreaker() {
        consecutiveTransientFailures.set(0);
        circuitOpenUntilMs.set(0L);
    }

    private static int clampTokens(int rawTokens) {
        if (rawTokens <= 0) return DEFAULT_MAX_TOKENS;
        return Math.max(MIN_TOKENS, Math.min(rawTokens, MAX_ALLOWED_TOKENS));
    }

    private static long clampTimeout(long rawMs) {
        if (rawMs <= 0) return DEFAULT_TIMEOUT_MS;
        return Math.max(MIN_TIMEOUT_MS, Math.min(rawMs, MAX_TIMEOUT_MS));
    }

    private static String stringValue(Object raw, String fallback) {
        if (raw == null) return fallback;
        String s = String.valueOf(raw).trim();
        return s.isBlank() ? fallback : s;
    }

    private static List<String> readStringList(Object raw) {
        if (!(raw instanceof Collection<?> col)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : col) {
            if (item != null) {
                String s = String.valueOf(item).trim();
                if (!s.isBlank()) out.add(s);
            }
        }
        return out;
    }

    private static ModelInvoker defaultHttpInvoker(int maxTokens, boolean enableThinking) {
        return (apiUrl, apiKey, model, prompt, timeoutMs) -> {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 10_000L)))
                    .build();
            Map<String, Object> body = Map.of(
                    "model", model,
                    "messages", List.of(Map.of("role", "user", "content", prompt)),
                    "temperature", 0.2,
                    "max_tokens", maxTokens,
                    "response_format", Map.of("type", "json_object"),
                    "chat_template_kwargs", Map.of("enable_thinking", enableThinking)
            );
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            return new ModelResponse(res.statusCode(), res.body());
        };
    }
}
