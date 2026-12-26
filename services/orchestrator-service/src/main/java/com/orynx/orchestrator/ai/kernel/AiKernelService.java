package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.IntelligenceRecommendation;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.MissionIntelligenceAssessRequest;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.MissionIntelligenceAssessResponse;
import com.orynx.orchestrator.agent.org.MissionIntelligenceService;
import com.orynx.orchestrator.agent.org.MissionOrganizationService;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.ModelPolicyCheckRequest;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.ModelPolicyCheckResponse;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.RecordUsageRequest;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Supplier;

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
    private final EnterpriseService enterpriseService;

    public AiKernelService(
            ModelRouter modelRouter,
            MissionIntelligenceService missionIntelligenceService,
            MissionOrganizationService organizationService
    ) {
        this(modelRouter, missionIntelligenceService, organizationService, null);
    }

    @Autowired
    public AiKernelService(
            ModelRouter modelRouter,
            MissionIntelligenceService missionIntelligenceService,
            MissionOrganizationService organizationService,
            @Autowired(required = false) EnterpriseService enterpriseService
    ) {
        this.modelRouter = modelRouter;
        this.missionIntelligenceService = missionIntelligenceService;
        this.organizationService = organizationService;
        this.enterpriseService = enterpriseService;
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

        if (request.orgKey() != null && !request.orgKey().isBlank()) {
            routing = enforceEnterprisePolicy(userId, request.orgKey().trim(), routing, estTokens, 0L, request.correlationId());
        }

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

    /**
     * Policy-governed model invocation: intentionally NOT @Transactional so denial audit
     * rows commit even when UnauthorizedException is thrown before provider invocation.
     */
    public ModelInvocationResult invokeGoverned(
            Long userId,
            String orgKey,
            String workspaceKey,
            ModelSelectionRequest selectionRequest,
            long currentDailyTokensUsed,
            String correlationId,
            int maxRetries,
            Supplier<String> primaryCall,
            Supplier<String> fallbackCall
    ) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (orgKey == null || orgKey.isBlank()) {
            throw new UnauthorizedException("orgKey is required for governed model invocation");
        }
        String trimmedOrg = orgKey.trim();
        int estTokens = selectionRequest != null && selectionRequest.estimatedContextTokens() > 0
                ? selectionRequest.estimatedContextTokens() : 4_096;

        ModelSelectionDecision routing = modelRouter.selectModel(selectionRequest);
        ModelSelectionDecision enforced = enforceEnterprisePolicy(
                userId, trimmedOrg, routing, estTokens, currentDailyTokensUsed, correlationId
        );

        Supplier<String> allowedFallback = null;
        if (fallbackCall != null && enforced.fallbackModelId() != null && !enforced.fallbackSelected()) {
            try {
                ModelPolicyCheckResponse fbCheck = enterpriseService.evaluateModelPolicy(
                        userId, trimmedOrg,
                        new ModelPolicyCheckRequest(enforced.provider(), enforced.fallbackModelId(), estTokens, currentDailyTokensUsed)
                );
                if (fbCheck.allowed()) {
                    allowedFallback = fallbackCall;
                }
            } catch (Exception ex) {
                log.warn("Fallback policy check failed closed for org={}: {}", trimmedOrg, ex.getMessage());
            }
        }

        Supplier<String> effectivePrimary = enforced.fallbackSelected() && fallbackCall != null
                ? fallbackCall : primaryCall;
        ModelInvocationResult result = modelRouter.invokeWithResilience(
                enforced, correlationId, maxRetries, effectivePrimary, allowedFallback
        );
        if (enforced.fallbackSelected() && !result.fallbackUsed()) {
            result = new ModelInvocationResult(
                    result.success(), result.provider(), result.modelId(), result.attempts(),
                    result.failureType(), true, result.latencyMs(),
                    result.promptTokens(), result.completionTokens(),
                    result.output(), result.errorMessage(), result.correlationId()
            );
        }

        String usageKey = "krn:" + trimmedOrg + ":" + (correlationId != null && !correlationId.isBlank()
                ? correlationId.trim() : UUID.randomUUID().toString());
        enterpriseService.recordUsage(userId, trimmedOrg, new RecordUsageRequest(
                usageKey, workspaceKey, "MODEL", result.provider(), result.modelId(),
                result.promptTokens(), result.completionTokens(), null, !result.success()
        ));
        enterpriseService.recordKernelAudit(
                userId, trimmedOrg, "KERNEL_MODEL_INVOKED", result.modelId(),
                result.success() ? "SUCCESS" : "FAILED",
                enforced.fallbackSelected() || result.fallbackUsed() ? "ALLOW_FALLBACK" : "ALLOW",
                correlationId
        );
        return result;
    }

    private ModelSelectionDecision enforceEnterprisePolicy(
            Long userId,
            String orgKey,
            ModelSelectionDecision routing,
            int estTokens,
            long currentDailyTokensUsed,
            String correlationId
    ) {
        if (enterpriseService == null) {
            throw new UnauthorizedException("Enterprise policy enforcement unavailable (fail closed)");
        }
        ModelPolicyCheckResponse check;
        try {
            check = enterpriseService.evaluateModelPolicy(
                    userId, orgKey,
                    new ModelPolicyCheckRequest(routing.provider(), routing.selectedModelId(), estTokens, currentDailyTokensUsed)
            );
        } catch (UnauthorizedException ex) {
            recordKernelAuditSafe(userId, orgKey, "KERNEL_POLICY_DENIED", routing.selectedModelId(), "DENIED", "POLICY_DENIED", correlationId);
            throw ex;
        } catch (Exception ex) {
            recordKernelAuditSafe(userId, orgKey, "KERNEL_POLICY_DENIED", routing.selectedModelId(), "DENIED", "POLICY_LOOKUP_FAILED", correlationId);
            throw new UnauthorizedException("Enterprise policy check failed (fail closed): " + ex.getMessage());
        }

        if (check.allowed()) {
            return routing;
        }

        boolean modelOrProviderDenied = "DENY_MODEL".equals(check.decision()) || "DENY_PROVIDER".equals(check.decision());
        if (modelOrProviderDenied && routing.fallbackModelId() != null) {
            try {
                ModelPolicyCheckResponse fbCheck = enterpriseService.evaluateModelPolicy(
                        userId, orgKey,
                        new ModelPolicyCheckRequest(routing.provider(), routing.fallbackModelId(), estTokens, currentDailyTokensUsed)
                );
                if (fbCheck.allowed()) {
                    return new ModelSelectionDecision(
                            RoutingPolicy.FALLBACK,
                            routing.provider(),
                            routing.fallbackModelId(),
                            null,
                            routing.providerStatus(),
                            routing.liveProviderConfigured(),
                            true,
                            "Primary model " + routing.selectedModelId() + " denied (" + check.decision()
                                    + "); routed to permitted fallback " + routing.fallbackModelId()
                    );
                }
            } catch (Exception ex) {
                log.warn("Fallback enterprise policy evaluation failed for org={}: {}", orgKey, ex.getMessage());
            }
        }

        recordKernelAuditSafe(userId, orgKey, "KERNEL_POLICY_DENIED", routing.selectedModelId(), "DENIED", check.decision(), correlationId);
        throw new UnauthorizedException("Enterprise policy denied model invocation (" + check.decision() + "): " + check.reason());
    }

    private void recordKernelAuditSafe(
            Long userId, String orgKey, String action, String resourceId,
            String outcome, String decision, String correlationId
    ) {
        try {
            enterpriseService.recordKernelAudit(userId, orgKey, action, resourceId, outcome, decision, correlationId);
        } catch (Exception ex) {
            log.warn("Failed to persist kernel denial audit for org={}: {}", orgKey, ex.getMessage());
        }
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
