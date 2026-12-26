package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.org.MissionOrganizationService;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Provider-neutral intelligent model router with bounded retries, failure classification,
 * circuit breaking, and honest provider availability reporting.
 */
@Component
@Slf4j
public class ModelRouter {

    public static final int DEFAULT_CIRCUIT_FAILURE_THRESHOLD = 3;
    public static final long DEFAULT_CIRCUIT_OPEN_MS = 30_000L;
    public static final int MAX_BOUNDED_RETRIES = 2;

    private final boolean nvidiaConfigured;
    private final MissionOrganizationService organizationService;
    private final Map<String, CircuitState> circuits = new ConcurrentHashMap<>();
    private final List<ModelDescriptor> catalog;

    @Autowired
    public ModelRouter(
            @Value("${nvidia.api.key:${NVIDIA_API_KEY:}}") String nvidiaApiKey,
            @Autowired(required = false) MissionOrganizationService organizationService
    ) {
        this.nvidiaConfigured = nvidiaApiKey != null && !nvidiaApiKey.isBlank();
        this.organizationService = organizationService;
        ModelProviderStatus baseStatus = this.nvidiaConfigured
                ? ModelProviderStatus.AVAILABLE
                : ModelProviderStatus.UNCONFIGURED;

        this.catalog = List.of(
                new ModelDescriptor("nvidia", "meta/llama-3.1-8b-instruct", RoutingPolicy.FAST,
                        16_384, true, false, null, baseStatus, 0, false),
                new ModelDescriptor("nvidia", "meta/llama-3.1-70b-instruct", RoutingPolicy.BALANCED,
                        32_768, true, true, null, baseStatus, 0, false),
                new ModelDescriptor("nvidia", "deepseek-ai/deepseek-r1", RoutingPolicy.REASONING,
                        65_536, true, true, null, baseStatus, 0, false),
                new ModelDescriptor("nvidia", "qwen/qwen2.5-coder-32b-instruct", RoutingPolicy.CODE,
                        32_768, true, true, null, baseStatus, 0, false),
                new ModelDescriptor("nvidia", "nvidia/llama-3.1-nemotron-70b-instruct", RoutingPolicy.LONG_CONTEXT,
                        131_072, true, true, null, baseStatus, 0, false),
                new ModelDescriptor("nvidia", "meta/llama-3.1-8b-instruct", RoutingPolicy.FALLBACK,
                        16_384, true, false, null, baseStatus, 0, false)
        );
    }

    public List<ModelDescriptor> listModels() {
        long now = System.currentTimeMillis();
        return catalog.stream().map(m -> {
            CircuitState cs = circuits.get(m.modelId());
            boolean open = cs != null && cs.isOpen(now);
            int failures = cs != null ? cs.failures.get() : 0;
            ModelProviderStatus st = open ? ModelProviderStatus.UNAVAILABLE : m.status();
            return new ModelDescriptor(
                    m.provider(), m.modelId(), m.policy(), m.maxContextTokens(),
                    m.supportsJson(), m.supportsCode(), m.costPer1kTokensUsd(),
                    st, failures, open
            );
        }).toList();
    }

    public ModelSelectionDecision selectModel(ModelSelectionRequest request) {
        RoutingPolicy policy = resolvePolicy(request);
        long now = System.currentTimeMillis();

        // Try preferred agent model if explicitly requested and circuit is closed
        if (request != null && request.preferredAgentModel() != null && !request.preferredAgentModel().isBlank()) {
            String pref = request.preferredAgentModel().trim();
            Optional<ModelDescriptor> matched = catalog.stream()
                    .filter(m -> m.modelId().equalsIgnoreCase(pref) && !isCircuitOpen(m.modelId(), now))
                    .findFirst();
            if (matched.isPresent()) {
                ModelDescriptor m = matched.get();
                return new ModelSelectionDecision(policy, m.provider(), m.modelId(),
                        "meta/llama-3.1-8b-instruct", m.status(), nvidiaConfigured, false,
                        "Selected agent-preferred model for policy " + policy);
            }
        }

        ModelDescriptor primary = catalog.stream()
                .filter(m -> m.policy() == policy)
                .findFirst()
                .orElse(catalog.get(0));

        if (!isCircuitOpen(primary.modelId(), now)) {
            String fallbackId = policy == RoutingPolicy.FALLBACK ? null : "meta/llama-3.1-8b-instruct";
            String reason = nvidiaConfigured
                    ? "Selected " + primary.modelId() + " for policy " + policy
                    : "Selected " + primary.modelId() + " (policy " + policy + "); live NVIDIA credentials UNCONFIGURED";
            return new ModelSelectionDecision(policy, primary.provider(), primary.modelId(),
                    fallbackId, primary.status(), nvidiaConfigured, false, reason);
        }

        // Circuit open -> route to first healthy fallback candidate
        ModelDescriptor fallback = catalog.stream()
                .filter(m -> !isCircuitOpen(m.modelId(), now))
                .findFirst()
                .orElse(catalog.get(catalog.size() - 1));

        return new ModelSelectionDecision(RoutingPolicy.FALLBACK, fallback.provider(), fallback.modelId(),
                null, isCircuitOpen(fallback.modelId(), now) ? ModelProviderStatus.UNAVAILABLE : fallback.status(),
                nvidiaConfigured, true,
                "Primary model " + primary.modelId() + " circuit open; routed to fallback " + fallback.modelId());
    }

    /**
     * Executes a model call with bounded retries, failure classification, circuit breaker
     * protection, and automatic fallback. Never retries AUTH_ERROR or INVALID_RESPONSE.
     */
    public ModelInvocationResult invokeWithResilience(
            ModelSelectionDecision selection,
            String correlationId,
            int maxRetries,
            Supplier<String> primaryCall,
            Supplier<String> fallbackCall
    ) {
        int boundedRetries = Math.max(0, Math.min(maxRetries, MAX_BOUNDED_RETRIES));
        long start = System.currentTimeMillis();
        String primaryId = selection.selectedModelId();

        if (isCircuitOpen(primaryId, start)) {
            return tryFallback(selection, correlationId, 0, ProviderFailureType.CIRCUIT_OPEN, start, fallbackCall);
        }

        ProviderFailureType lastFailure = null;
        String lastError = null;
        int attempts = 0;

        for (int i = 0; i <= boundedRetries; i++) {
            attempts++;
            try {
                String out = primaryCall.get();
                if (out == null || out.isBlank()) {
                    recordFailure(primaryId);
                    lastFailure = ProviderFailureType.INVALID_RESPONSE;
                    lastError = "Empty model response";
                    break;
                }
                recordSuccess(primaryId);
                return new ModelInvocationResult(true, selection.provider(), primaryId, attempts,
                        null, false, System.currentTimeMillis() - start, null, null, out, null, correlationId);
            } catch (Exception ex) {
                lastFailure = classifyFailure(ex);
                lastError = redactSafe(ex.getMessage());
                recordFailure(primaryId);
                if (lastFailure == ProviderFailureType.AUTH_ERROR || lastFailure == ProviderFailureType.INVALID_RESPONSE) {
                    break;
                }
            }
        }

        if (fallbackCall != null && lastFailure != ProviderFailureType.AUTH_ERROR) {
            return tryFallback(selection, correlationId, attempts, lastFailure, start, fallbackCall);
        }

        return new ModelInvocationResult(false, selection.provider(), primaryId, attempts,
                lastFailure, false, System.currentTimeMillis() - start, null, null, null, lastError, correlationId);
    }

    public boolean isCircuitOpen(String modelId, long nowEpochMs) {
        CircuitState cs = circuits.get(modelId);
        return cs != null && cs.isOpen(nowEpochMs);
    }

    public void recordSuccess(String modelId) {
        CircuitState cs = circuits.get(modelId);
        if (cs != null) {
            cs.failures.set(0);
            cs.openUntilEpochMs = 0L;
        }
    }

    public void recordFailure(String modelId) {
        CircuitState cs = circuits.computeIfAbsent(modelId, k -> new CircuitState());
        int count = cs.failures.incrementAndGet();
        if (count >= DEFAULT_CIRCUIT_FAILURE_THRESHOLD) {
            cs.openUntilEpochMs = System.currentTimeMillis() + DEFAULT_CIRCUIT_OPEN_MS;
        }
    }

    private ModelInvocationResult tryFallback(
            ModelSelectionDecision selection,
            String correlationId,
            int primaryAttempts,
            ProviderFailureType primaryFailure,
            long startMs,
            Supplier<String> fallbackCall
    ) {
        if (fallbackCall == null) {
            return new ModelInvocationResult(false, selection.provider(), selection.selectedModelId(),
                    primaryAttempts, primaryFailure, false, System.currentTimeMillis() - startMs,
                    null, null, null, "Primary unavailable and no fallback configured", correlationId);
        }
        String fbId = selection.fallbackModelId() != null ? selection.fallbackModelId() : "meta/llama-3.1-8b-instruct";
        try {
            String fbOut = fallbackCall.get();
            if (fbOut != null && !fbOut.isBlank()) {
                recordSuccess(fbId);
                return new ModelInvocationResult(true, selection.provider(), fbId, primaryAttempts + 1,
                        null, true, System.currentTimeMillis() - startMs, null, null, fbOut, null, correlationId);
            }
            return new ModelInvocationResult(false, selection.provider(), fbId, primaryAttempts + 1,
                    ProviderFailureType.INVALID_RESPONSE, true, System.currentTimeMillis() - startMs,
                    null, null, null, "Fallback returned empty response", correlationId);
        } catch (Exception ex) {
            recordFailure(fbId);
            return new ModelInvocationResult(false, selection.provider(), fbId, primaryAttempts + 1,
                    classifyFailure(ex), true, System.currentTimeMillis() - startMs,
                    null, null, null, redactSafe(ex.getMessage()), correlationId);
        }
    }

    private RoutingPolicy resolvePolicy(ModelSelectionRequest req) {
        if (req == null) return RoutingPolicy.BALANCED;
        if (req.preferredPolicy() != null) return req.preferredPolicy();
        if (req.estimatedContextTokens() > 32_768) return RoutingPolicy.LONG_CONTEXT;
        if (req.requiresCode() || req.classification() == TaskClassification.CODE_GENERATION) return RoutingPolicy.CODE;
        if (req.classification() == TaskClassification.SECURITY_AUDIT
                || req.classification() == TaskClassification.PLANNING
                || "COMPLEX".equalsIgnoreCase(req.complexity())) {
            return RoutingPolicy.REASONING;
        }
        if (req.preferLowLatency() || "SIMPLE".equalsIgnoreCase(req.complexity())) return RoutingPolicy.FAST;
        return RoutingPolicy.BALANCED;
    }

    private ProviderFailureType classifyFailure(Exception ex) {
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("401") || msg.contains("403") || msg.contains("unauthorized") || msg.contains("api key")) {
            return ProviderFailureType.AUTH_ERROR;
        }
        if (msg.contains("429") || msg.contains("rate limit")) return ProviderFailureType.RATE_LIMIT;
        if (msg.contains("timeout") || msg.contains("timed out")) return ProviderFailureType.TIMEOUT;
        if (msg.contains("json") || msg.contains("parse") || msg.contains("malformed")) {
            return ProviderFailureType.INVALID_RESPONSE;
        }
        return ProviderFailureType.UNAVAILABLE;
    }

    private String redactSafe(String msg) {
        if (msg == null) return "unknown error";
        return organizationService != null ? organizationService.redactSecretsForModel(msg) : msg;
    }

    private static final class CircuitState {
        final AtomicInteger failures = new AtomicInteger(0);
        volatile long openUntilEpochMs = 0L;

        boolean isOpen(long nowEpochMs) {
            return openUntilEpochMs > nowEpochMs;
        }
    }
}
