package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.IntelligenceRecommendation;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.MissionIntelligenceAssessResponse;

import java.util.List;
import java.util.Map;

/**
 * Phase 7 data contracts for the ORYNX AI Kernel & Model Intelligence layer.
 *
 * <p>Core principle: AI Kernel decides what should happen; planning determines how;
 * governed runtime executes; human approval controls sensitive actions.
 */
public final class AiKernelDtos {

    private AiKernelDtos() {
    }

    public enum RoutingPolicy {
        FAST,
        BALANCED,
        REASONING,
        CODE,
        LONG_CONTEXT,
        FALLBACK
    }

    public enum TaskClassification {
        INTENT_ANALYSIS,
        PLANNING,
        CODE_GENERATION,
        ANALYSIS,
        REVIEW,
        SECURITY_AUDIT,
        COMMUNICATION
    }

    public enum ModelProviderStatus {
        AVAILABLE,
        DEGRADED,
        UNAVAILABLE,
        UNCONFIGURED
    }

    public enum ProviderFailureType {
        TIMEOUT,
        RATE_LIMIT,
        AUTH_ERROR,
        UNAVAILABLE,
        INVALID_RESPONSE,
        CIRCUIT_OPEN
    }

    public enum KernelDecisionStage {
        MODEL_REASONING,
        VALIDATED_DECISION,
        PROPOSED_ACTION,
        APPROVED_ACTION,
        EXECUTED_ACTION
    }

    public record ModelDescriptor(
            String provider,
            String modelId,
            RoutingPolicy policy,
            int maxContextTokens,
            boolean supportsJson,
            boolean supportsCode,
            Double costPer1kTokensUsd,
            ModelProviderStatus status,
            int consecutiveFailures,
            boolean circuitOpen
    ) {
    }

    public record ModelSelectionRequest(
            RoutingPolicy preferredPolicy,
            TaskClassification classification,
            String complexity,
            int estimatedContextTokens,
            boolean requiresCode,
            boolean preferLowLatency,
            String preferredAgentModel
    ) {
    }

    public record ModelSelectionDecision(
            RoutingPolicy resolvedPolicy,
            String provider,
            String selectedModelId,
            String fallbackModelId,
            ModelProviderStatus providerStatus,
            boolean liveProviderConfigured,
            boolean fallbackSelected,
            String reason
    ) {
    }

    public record ModelInvocationResult(
            boolean success,
            String provider,
            String modelId,
            int attempts,
            ProviderFailureType failureType,
            boolean fallbackUsed,
            long latencyMs,
            Integer promptTokens,
            Integer completionTokens,
            String output,
            String errorMessage,
            String correlationId
    ) {
    }

    public record KernelReasonRequest(
            String intent,
            String complexity,
            RoutingPolicy preferredPolicy,
            Integer estimatedContextTokens,
            Map<String, String> taskStatuses,
            Map<String, Integer> taskRetryCounts,
            String correlationId,
            String orgKey,
            String workspaceKey
    ) {
        public KernelReasonRequest(
                String intent,
                String complexity,
                RoutingPolicy preferredPolicy,
                Integer estimatedContextTokens,
                Map<String, String> taskStatuses,
                Map<String, Integer> taskRetryCounts,
                String correlationId
        ) {
            this(intent, complexity, preferredPolicy, estimatedContextTokens,
                    taskStatuses, taskRetryCounts, correlationId, null, null);
        }
    }

    public record SemanticMemoryRetrievalSummary(
            boolean enabled,
            boolean degraded,
            int includedCount,
            int droppedCount,
            int totalChars,
            boolean promptInjectionFiltered,
            List<Long> includedMemoryIds,
            String untrustedContextBlock
    ) {
    }

    public record KernelDecisionResponse(
            String decisionId,
            String missionId,
            String redactedIntent,
            TaskClassification classification,
            String riskLevel,
            KernelDecisionStage stage,
            ModelSelectionDecision routingDecision,
            MissionIntelligenceAssessResponse assessment,
            List<IntelligenceRecommendation> recommendations,
            boolean requiresHumanApproval,
            boolean authorizesSensitiveOperations,
            int contextBytes,
            boolean secretsRedacted,
            String correlationId,
            long timestamp,
            SemanticMemoryRetrievalSummary semanticMemory
    ) {
        public KernelDecisionResponse(
                String decisionId,
                String missionId,
                String redactedIntent,
                TaskClassification classification,
                String riskLevel,
                KernelDecisionStage stage,
                ModelSelectionDecision routingDecision,
                MissionIntelligenceAssessResponse assessment,
                List<IntelligenceRecommendation> recommendations,
                boolean requiresHumanApproval,
                boolean authorizesSensitiveOperations,
                int contextBytes,
                boolean secretsRedacted,
                String correlationId,
                long timestamp
        ) {
            this(decisionId, missionId, redactedIntent, classification, riskLevel, stage, routingDecision,
                    assessment, recommendations, requiresHumanApproval, authorizesSensitiveOperations,
                    contextBytes, secretsRedacted, correlationId, timestamp, null);
        }
    }
}
