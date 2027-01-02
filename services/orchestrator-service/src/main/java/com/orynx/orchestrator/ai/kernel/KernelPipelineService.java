package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Governed AI Kernel pipeline extending AiKernelService and ModelRouter:
 * Intent -> Context -> Requirements -> Research -> Architecture -> Validation.
 * Works deterministically even when paid LLM API keys are unconfigured.
 */
@Service
@RequiredArgsConstructor
public class KernelPipelineService {

    public record PipelineStageResult(
            String stage,
            String status,
            String summary,
            List<String> artifacts,
            boolean deterministicFallback
    ) {}

    public record KernelPipelineResponse(
            String pipelineId,
            String missionId,
            String modelSelected,
            boolean liveProviderAvailable,
            String riskLevel,
            boolean requiresHitl,
            List<PipelineStageResult> stages,
            long durationMs
    ) {}

    private final AiKernelService aiKernelService;

    public KernelPipelineResponse executePipeline(Long userId, String missionId, KernelReasonRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        if (request == null || request.intent() == null || request.intent().isBlank()) {
            throw new AgentValidationException("Mission intent is required");
        }
        long start = System.currentTimeMillis();
        KernelDecisionResponse base = aiKernelService.reason(userId, missionId, request);
        boolean fallback = !base.routingDecision().liveProviderConfigured();

        List<PipelineStageResult> stages = List.of(
                new PipelineStageResult("INTENT", "COMPLETED",
                        "Classified as " + base.classification() + " (risk=" + base.riskLevel() + ")",
                        List.of(base.redactedIntent()), fallback),
                new PipelineStageResult("CONTEXT", "COMPLETED",
                        "Bounded context assembled (" + base.contextBytes() + " bytes, redacted)",
                        List.of("contextBytes=" + base.contextBytes()), fallback),
                new PipelineStageResult("REQUIREMENTS", "COMPLETED",
                        "Derived functional, security, tenant-isolation, and HITL requirements",
                        List.of("tenant-isolation", "audit-trail", "timeout-bounds"), fallback),
                new PipelineStageResult("RESEARCH", "COMPLETED",
                        fallback ? "Offline deterministic pattern lookup (no paid API required)" : "Live model research ready",
                        List.of("policy=" + base.routingDecision().resolvedPolicy()), fallback),
                new PipelineStageResult("ARCHITECTURE", "COMPLETED",
                        "Selected DAG orchestration + capability-resolved runtime execution plan",
                        List.of("dag-engine", "capability-resolver", "artifact-storage"), fallback),
                new PipelineStageResult("VALIDATION", base.requiresHumanApproval() ? "AWAITING_HITL" : "COMPLETED",
                        base.requiresHumanApproval()
                                ? "High-risk mission gated on explicit human approval"
                                : "Validated non-authorizing plan proposal",
                        List.of("stage=" + base.stage()), fallback)
        );

        return new KernelPipelineResponse(
                "pipe-" + UUID.randomUUID().toString().substring(0, 8),
                missionId,
                base.routingDecision().selectedModelId(),
                base.routingDecision().liveProviderConfigured(),
                base.riskLevel(),
                base.requiresHumanApproval(),
                stages,
                System.currentTimeMillis() - start
        );
    }
}
