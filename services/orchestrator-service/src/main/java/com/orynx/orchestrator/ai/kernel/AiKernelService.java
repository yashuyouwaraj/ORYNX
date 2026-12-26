package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.IntelligenceRecommendation;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.MissionIntelligenceAssessRequest;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.MissionIntelligenceAssessResponse;
import com.orynx.orchestrator.agent.org.MissionIntelligenceService;
import com.orynx.orchestrator.agent.org.MissionOrganizationService;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Central ORYNX AI Kernel orchestrating intent classification, risk assessment,
 * model selection, and governed delegation into Phase 6 {@link MissionIntelligenceService}.
 *
 * <p>Never bypasses the DAG engine, MissionLifecycleService, or human approval gates.
 */
@Service
@Slf4j
public class AiKernelService {

    private final ModelRouter modelRouter;
    private final MissionIntelligenceService missionIntelligenceService;
    private final MissionOrganizationService organizationService;

    @Autowired
    public AiKernelService(
            ModelRouter modelRouter,
            MissionIntelligenceService missionIntelligenceService,
            MissionOrganizationService organizationService
    ) {
        this.modelRouter = modelRouter;
        this.missionIntelligenceService = missionIntelligenceService;
        this.organizationService = organizationService;
    }

    public List<ModelDescriptor> listAvailableModels() {
        return modelRouter.listModels();
    }

    public ModelSelectionDecision routeModel(ModelSelectionRequest request) {
        return modelRouter.selectModel(request);
    }

    /**
     * Structured kernel reasoning lifecycle:
     * intent -> redact -> classify -> assess risk -> select model -> delegate to Phase 6 intelligence
     * -> return validated, non-authorizing proposal/decision.
     */
    @Transactional(readOnly = true)
    public KernelDecisionResponse reason(Long userId, String missionId, KernelReasonRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null || request.intent() == null || request.intent().isBlank()) {
            throw new AgentValidationException("Mission intent is required");
        }

        String redactedIntent = organizationService.redactSecretsForModel(request.intent().trim());
        TaskClassification classification = classifyIntent(redactedIntent);
        String riskLevel = classifyRisk(redactedIntent, classification);

        int estTokens = request.estimatedContextTokens() != null && request.estimatedContextTokens() > 0
                ? request.estimatedContextTokens() : 4_096;
        boolean requiresCode = classification == TaskClassification.CODE_GENERATION;

        ModelSelectionDecision routing = modelRouter.selectModel(new ModelSelectionRequest(
                request.preferredPolicy(),
                classification,
                request.complexity() != null ? request.complexity() : "STANDARD",
                estTokens,
                requiresCode,
                request.preferredPolicy() == RoutingPolicy.FAST,
                null
        ));

        MissionIntelligenceAssessResponse assessment = null;
        List<IntelligenceRecommendation> recs = List.of();
        int ctxBytes = 0;

        if (missionId != null && !missionId.isBlank()) {
            assessment = missionIntelligenceService.assess(userId, missionId, new MissionIntelligenceAssessRequest(
                    request.taskStatuses(),
                    request.taskRetryCounts(),
                    Map.of(),
                    Set.of(),
                    Map.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    false,
                    request.correlationId()
            ));
            recs = assessment.recommendations();
            ctxBytes = assessment.context().contextBytes();
        }

        boolean requiresApproval = "HIGH".equals(riskLevel) || "CRITICAL".equals(riskLevel)
                || recs.stream().anyMatch(IntelligenceRecommendation::requiresApproval);

        KernelDecisionStage stage = requiresApproval
                ? KernelDecisionStage.PROPOSED_ACTION
                : KernelDecisionStage.VALIDATED_DECISION;

        return new KernelDecisionResponse(
                "krn-" + UUID.randomUUID().toString().substring(0, 8),
                missionId,
                redactedIntent,
                classification,
                riskLevel,
                stage,
                routing,
                assessment,
                recs,
                requiresApproval,
                false,
                ctxBytes,
                true,
                request.correlationId(),
                System.currentTimeMillis()
        );
    }

    public TaskClassification classifyIntent(String text) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (containsAny(lower, "security", "auth", "oauth", "secret", "vulnerability", "compliance", "permission")) {
            return TaskClassification.SECURITY_AUDIT;
        }
        if (containsAny(lower, "code", "implement", "refactor", "bug", "patch", "pr ", "github", "api")) {
            return TaskClassification.CODE_GENERATION;
        }
        if (containsAny(lower, "review", "verify", "audit", "validate", "qa", "test")) {
            return TaskClassification.REVIEW;
        }
        if (containsAny(lower, "email", "gmail", "slack", "notify", "message", "reply", "announce")) {
            return TaskClassification.COMMUNICATION;
        }
        if (containsAny(lower, "plan", "roadmap", "strategy", "architecture", "design", "organize")) {
            return TaskClassification.PLANNING;
        }
        if (containsAny(lower, "analyze", "data", "metric", "forecast", "sheet", "excel", "report")) {
            return TaskClassification.ANALYSIS;
        }
        return TaskClassification.INTENT_ANALYSIS;
    }

    public String classifyRisk(String text, TaskClassification classification) {
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (containsAny(lower, "delete", "drop", "destroy", "wipe", "purge", "payment", "refund", "transfer")) {
            return "CRITICAL";
        }
        if (containsAny(lower, "production", "prod", "deploy", "secret", "credential", "rotate", "permission")) {
            return "HIGH";
        }
        if (classification == TaskClassification.SECURITY_AUDIT || classification == TaskClassification.COMMUNICATION) {
            return "HIGH";
        }
        if (classification == TaskClassification.CODE_GENERATION || classification == TaskClassification.PLANNING) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }
}
