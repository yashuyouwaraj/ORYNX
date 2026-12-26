package com.orynx.orchestrator.agent.org;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.CoordinatorAssessment;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.CoordinatorAssessmentRequest;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.MemoryKnowledgeType;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.SharedContextWriteRequest;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.SharedContextWriteResponse;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionStateResponse;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanDiffResult;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanVersionSnapshot;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.RevisePlanRequest;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.AgentDefinition;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.DepartmentType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionTaskNode;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.PlanMissionRequest;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Phase 6: Autonomous Mission Intelligence & Adaptive Planning.
 *
 * <p>Reuses {@link MissionLifecycleService}, {@link MissionOrganizationService},
 * and {@link MissionCoordinationService} (which delegates to {@code OrganizationalMemoryService}).
 * Never creates a parallel planner, DAG engine, agent registry, or memory store.
 *
 * <p>AI Kernel reasons and proposes; governed runtime executes; human approval controls sensitive actions.
 */
@Service
@Slf4j
public class MissionIntelligenceService {

    public static final int MAX_CONTEXT_BYTES = 16_384;
    private static final int DEFAULT_MAX_RETRIES = 2;

    private final MissionLifecycleService lifecycleService;
    private final MissionOrganizationService organizationService;
    private final MissionCoordinationService coordinationService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public MissionIntelligenceService(
            MissionLifecycleService lifecycleService,
            MissionOrganizationService organizationService,
            MissionCoordinationService coordinationService
    ) {
        this.lifecycleService = lifecycleService;
        this.organizationService = organizationService;
        this.coordinationService = coordinationService;
    }

    /**
     * Builds a bounded, secret-redacted mission intelligence context from persisted
     * mission state and runtime observations, then produces evidence-backed recommendations.
     * Never executes sensitive operations or mutates plan state.
     */
    @Transactional(readOnly = true)
    public MissionIntelligenceAssessResponse assess(
            Long userId,
            String missionId,
            MissionIntelligenceAssessRequest request
    ) {
        requireUserId(userId);
        MissionStateResponse state = lifecycleService.getState(userId, missionId);
        PlanVersionSnapshot latest = latestVersion(userId, missionId);
        MissionOrganizationPlan plan = latest.plan();

        Map<String, String> statuses = request != null && request.taskStatuses() != null
                ? request.taskStatuses() : Map.of();
        Map<String, Integer> retryCounts = request != null && request.taskRetryCounts() != null
                ? request.taskRetryCounts() : Map.of();
        Map<String, String> availability = request != null && request.agentAvailability() != null
                ? request.agentAvailability() : Map.of();
        Set<String> pendingApprovals = request != null && request.pendingApprovalTaskKeys() != null
                ? request.pendingApprovalTaskKeys() : Set.of();
        List<String> missingCaps = request != null && request.missingCapabilities() != null
                ? request.missingCapabilities() : List.of();
        List<String> activeConflicts = request != null && request.activeConflictIds() != null
                ? request.activeConflictIds() : List.of();
        List<String> connectors = request != null && request.availableConnectors() != null
                ? request.availableConnectors() : List.of();
        boolean deadlineAtRisk = request != null && Boolean.TRUE.equals(request.deadlineAtRisk());

        CoordinatorAssessment coord = coordinationService.assessMission(new CoordinatorAssessmentRequest(
                missionId, plan, statuses, availability, pendingApprovals, activeConflicts
        ));

        List<String> runningTasks = new ArrayList<>();
        for (MissionTaskNode t : plan.tasks()) {
            String st = statuses.getOrDefault(t.taskKey(), "PENDING").toUpperCase(Locale.ROOT);
            if ("RUNNING".equals(st)) {
                runningTasks.add(t.taskKey());
            }
        }

        Map<String, Object> safeOutputs = redactAndBoundOutputs(
                request != null ? request.upstreamOutputs() : null
        );
        List<String> safeFindings = request != null && request.validatedFindings() != null
                ? request.validatedFindings().stream()
                    .filter(Objects::nonNull)
                    .map(organizationService::redactSecretsForModel)
                    .limit(20)
                    .toList()
                : List.of();

        List<String> risks = new ArrayList<>();
        if (deadlineAtRisk) risks.add("DEADLINE_AT_RISK");
        if (!coord.failedTasks().isEmpty()) risks.add("TASK_FAILURES");
        if (!missingCaps.isEmpty()) risks.add("MISSING_CAPABILITIES");
        if (!activeConflicts.isEmpty()) risks.add("UNRESOLVED_CONFLICTS");
        if (!pendingApprovals.isEmpty()) risks.add("PENDING_HUMAN_APPROVALS");

        List<DepartmentType> depts = plan.departments() != null ? plan.departments() : List.of();
        List<String> agentKeys = plan.agents() != null
                ? plan.agents().stream().map(AgentDefinition::agentKey).toList() : List.of();

        MissionIntelligenceContext baseContext = new MissionIntelligenceContext(
                missionId,
                state.workflowId(),
                organizationService.redactSecretsForModel(plan.goal()),
                plan.completionCriteria() != null && !plan.completionCriteria().isEmpty()
                        ? plan.completionCriteria().get(0) : "Mission completion criteria satisfied",
                latest.version(),
                latest.planHash(),
                state.state(),
                coord.overallStatus(),
                depts,
                agentKeys,
                coord.completedTasks(),
                runningTasks,
                coord.blockedTasks(),
                coord.failedTasks(),
                new ArrayList<>(pendingApprovals),
                plan.completionCriteria() != null ? plan.completionCriteria() : List.of(),
                safeOutputs,
                safeFindings,
                risks,
                connectors,
                true,
                0
        );
        int ctxBytes = estimateBytes(baseContext);
        MissionIntelligenceContext context = new MissionIntelligenceContext(
                baseContext.missionId(), baseContext.workflowId(), baseContext.objective(),
                baseContext.expectedOutcome(), baseContext.planVersion(), baseContext.planHash(),
                baseContext.missionState(), baseContext.executionState(), baseContext.departments(),
                baseContext.agentKeys(), baseContext.completedTasks(), baseContext.runningTasks(),
                baseContext.blockedTasks(), baseContext.failedTasks(), baseContext.pendingApprovals(),
                baseContext.acceptanceCriteria(), baseContext.upstreamOutputs(), baseContext.validatedFindings(),
                baseContext.risksAndConstraints(), baseContext.availableConnectors(), true, ctxBytes
        );

        List<IntelligenceRecommendation> recs = buildRecommendations(
                plan, coord, retryCounts, availability, pendingApprovals, missingCaps, activeConflicts, deadlineAtRisk
        );
        boolean reviseRecommended = recs.stream().anyMatch(r -> r.action() == RecommendationAction.REVISE_PLAN);

        return new MissionIntelligenceAssessResponse(
                context,
                coord.overallStatus(),
                recs,
                reviseRecommended,
                false,
                "ASSESSMENT",
                System.currentTimeMillis()
        );
    }

    /**
     * Generates or validates a proposed adaptive plan revision and computes its diff against
     * the current immutable version. NEVER mutates or overwrites the current plan.
     */
    @Transactional(readOnly = true)
    public ProposedAdaptivePlanResponse proposeAdaptivePlan(
            Long userId,
            String missionId,
            ProposeAdaptivePlanRequest request
    ) {
        requireUserId(userId);
        if (request == null) {
            throw new AgentValidationException("ProposeAdaptivePlanRequest is required");
        }
        PlanVersionSnapshot current = latestVersion(userId, missionId);
        MissionOrganizationPlan candidatePlan = request.proposedPlan();
        String plannerSource = "PROVIDED_REVISION";

        if (candidatePlan == null) {
            String nextGoal = (request.changedObjective() != null && !request.changedObjective().isBlank())
                    ? organizationService.redactSecretsForModel(request.changedObjective().trim())
                    : current.plan().goal();
            candidatePlan = organizationService.planOrganization(new PlanMissionRequest(
                    missionId,
                    nextGoal,
                    List.of(),
                    current.plan().departments() != null && current.plan().departments().contains(DepartmentType.SECURITY),
                    DEFAULT_MAX_RETRIES,
                    Boolean.TRUE.equals(request.useAiPlanner())
            ));
            plannerSource = candidatePlan.observability() != null
                    && candidatePlan.observability().get("plannerSource") instanceof String s
                    ? s : "DETERMINISTIC";
        }

        List<String> validationErrors = new ArrayList<>();
        try {
            organizationService.validatePlanDag(candidatePlan);
        } catch (AgentValidationException ex) {
            validationErrors.add(ex.getMessage());
        }

        Set<String> completed = request.completedTaskKeys() != null ? request.completedTaskKeys() : Set.of();
        Set<String> running = request.runningTaskKeys() != null ? request.runningTaskKeys() : Set.of();

        PlanDiffResult diff = lifecycleService.computeDiff(
                current.version(),
                current.version() + 1,
                current.plan(),
                candidatePlan,
                completed,
                running
        );

        if (diff.affectsCompletedOrRunning()) {
            validationErrors.add("Proposed revision removes or modifies completed/running task(s)");
        }

        boolean valid = validationErrors.isEmpty();
        return new ProposedAdaptivePlanResponse(
                "prop-" + UUID.randomUUID().toString().substring(0, 8),
                missionId,
                current.version(),
                current.planHash(),
                candidatePlan,
                diff,
                valid,
                validationErrors,
                plannerSource,
                diff.requiresReapproval(),
                valid ? "PROPOSED" : "PROPOSED_INVALID",
                System.currentTimeMillis()
        );
    }

    /**
     * Applies a validated adaptive plan revision strictly through Phase 4
     * {@link MissionLifecycleService#revisePlan}, preserving optimistic locking,
     * completed/running task protection, immutable version history, and approval revocation.
     */
    @Transactional
    public ApplyAdaptiveRevisionResponse applyApprovedRevision(
            Long userId,
            String missionId,
            ApplyAdaptiveRevisionRequest request
    ) {
        requireUserId(userId);
        if (request == null || request.proposedPlan() == null) {
            throw new AgentValidationException("proposedPlan is required");
        }
        PlanVersionSnapshot current = latestVersion(userId, missionId);
        if (request.expectedBaseVersion() > 0 && request.expectedBaseVersion() != current.version()) {
            return new ApplyAdaptiveRevisionResponse(
                    false, missionId, current.version(), current.version(), false,
                    lifecycleService.getState(userId, missionId).state(),
                    "REJECTED_STALE_BASE",
                    "Stale base version: expected v" + current.version() + " got v" + request.expectedBaseVersion()
            );
        }

        organizationService.validatePlanDag(request.proposedPlan());
        Set<String> completed = request.completedTaskKeys() != null ? request.completedTaskKeys() : Set.of();
        Set<String> running = request.runningTaskKeys() != null ? request.runningTaskKeys() : Set.of();

        PlanDiffResult preDiff = lifecycleService.computeDiff(
                current.version(), current.version() + 1, current.plan(), request.proposedPlan(), completed, running
        );
        if (preDiff.affectsCompletedOrRunning()) {
            return new ApplyAdaptiveRevisionResponse(
                    false, missionId, current.version(), current.version(), false,
                    lifecycleService.getState(userId, missionId).state(),
                    "REJECTED_PROTECTED_TASKS",
                    "Cannot remove completed or running tasks in adaptive revision"
            );
        }

        PlanVersionSnapshot saved = lifecycleService.revisePlan(userId, missionId, new RevisePlanRequest(
                request.proposedPlan(),
                request.reason() != null ? request.reason() : "Adaptive mission plan revision",
                completed,
                running,
                request.correlationId()
        ));
        MissionStateResponse updatedState = lifecycleService.getState(userId, missionId);
        return new ApplyAdaptiveRevisionResponse(
                true, missionId, current.version(), saved.version(),
                preDiff.requiresReapproval(), updatedState.state(),
                preDiff.requiresReapproval() ? "APPLIED_AWAITING_APPROVAL" : "APPLIED",
                "Applied immutable plan v" + saved.version() + " via MissionLifecycleService"
        );
    }

    /**
     * Persists validated mission learning via existing {@link MissionCoordinationService#writeSharedContext}
     * (backed by {@code OrganizationalMemoryService}) with provenance, secret redaction, and reviewer gates.
     */
    @Transactional
    public RecordMissionLearningResponse recordLearning(
            Long userId,
            String missionId,
            RecordMissionLearningRequest request
    ) {
        requireUserId(userId);
        if (request == null || request.category() == null || request.learningKey() == null || request.learningKey().isBlank()) {
            throw new AgentValidationException("category and learningKey are required");
        }
        MemoryKnowledgeType knowledgeType = switch (request.category()) {
            case VALIDATED_FINDING, SUCCESS_PATTERN -> MemoryKnowledgeType.VALIDATED_FINDING;
            case REVIEWER_FEEDBACK, MISSION_LESSON -> MemoryKnowledgeType.DECISION;
            case FAILED_APPROACH -> MemoryKnowledgeType.OBSERVATION;
            case CAPABILITY_OBSERVATION -> MemoryKnowledgeType.HYPOTHESIS;
        };

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("learningCategory", request.category().name());
        content.put("provenanceAgent", request.sourceAgentKey() != null ? request.sourceAgentKey() : "system");
        if (request.content() != null) {
            content.putAll(request.content());
        }

        SharedContextWriteResponse written = coordinationService.writeSharedContext(userId, new SharedContextWriteRequest(
                missionId,
                request.workflowId(),
                request.department(),
                request.sourceAgentKey(),
                knowledgeType,
                "learn-" + request.learningKey().trim(),
                content,
                request.evidenceRefs(),
                request.validatedByReviewer(),
                request.ttlSeconds()
        ));

        return new RecordMissionLearningResponse(
                written.stored(),
                missionId,
                request.category(),
                written.memoryKey(),
                written.scope(),
                written.scopeKey(),
                written.reason()
        );
    }

    private List<IntelligenceRecommendation> buildRecommendations(
            MissionOrganizationPlan plan,
            CoordinatorAssessment coord,
            Map<String, Integer> retryCounts,
            Map<String, String> availability,
            Set<String> pendingApprovals,
            List<String> missingCaps,
            List<String> activeConflicts,
            boolean deadlineAtRisk
    ) {
        List<IntelligenceRecommendation> recs = new ArrayList<>();
        int seq = 1;

        for (String taskKey : coord.failedTasks()) {
            MissionTaskNode node = findTask(plan, taskKey);
            int attempts = retryCounts.getOrDefault(taskKey, 0);
            int maxRetries = node != null ? node.maxRetries() : DEFAULT_MAX_RETRIES;
            if (attempts < maxRetries) {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq++, RecommendationAction.RETRY,
                        "Task failed within bounded retry limit (" + attempts + "/" + maxRetries + ")",
                        List.of("task:" + taskKey), List.of(taskKey),
                        node != null ? List.of(node.assignedAgentKey()) : List.of(),
                        "MEDIUM", "Recover transient failure without plan mutation",
                        List.of("workflow.execute"), false, false
                ));
            } else if (node != null && node.fallbackAgentKey() != null && !node.fallbackAgentKey().isBlank()) {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq++, RecommendationAction.REASSIGN,
                        "Retries exhausted; fallback agent available for governed reassignment",
                        List.of("task:" + taskKey, "agent:" + node.fallbackAgentKey()),
                        List.of(taskKey), List.of(node.assignedAgentKey(), node.fallbackAgentKey()),
                        "HIGH", "Reassign task through governed plan revision",
                        List.of("mission.revise"), true, true
                ));
            } else {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq++, RecommendationAction.ESCALATE_HUMAN,
                        "Task failed with retries exhausted and no eligible fallback agent",
                        List.of("task:" + taskKey), List.of(taskKey),
                        node != null ? List.of(node.assignedAgentKey()) : List.of(),
                        "HIGH", "Require operator intervention or objective revision",
                        List.of("mission.approve"), true, true
                ));
            }
        }

        for (String taskKey : pendingApprovals) {
            recs.add(new IntelligenceRecommendation(
                    "rec-" + seq++, RecommendationAction.REQUEST_APPROVAL,
                    "Task is gated by a human approval checkpoint",
                    List.of("approval:" + taskKey), List.of(taskKey), List.of(),
                    "HIGH", "Unblock gated task after explicit human approval",
                    List.of("mission.approve"), true, true
            ));
        }

        if (!missingCaps.isEmpty()) {
            recs.add(new IntelligenceRecommendation(
                    "rec-" + seq++, RecommendationAction.REVISE_PLAN,
                    "Missing required capabilities detected: " + String.join(", ", missingCaps),
                    missingCaps.stream().map(c -> "cap:" + c).toList(),
                    List.of(), List.of(),
                    "HIGH", "Revise plan to add capable specialist or request connector setup",
                    List.of("mission.revise"), true, true
            ));
        }

        if (!activeConflicts.isEmpty()) {
            recs.add(new IntelligenceRecommendation(
                    "rec-" + seq++, RecommendationAction.ESCALATE_HUMAN,
                    "Active unresolved agent conflicts require review/escalation",
                    activeConflicts.stream().map(c -> "conflict:" + c).toList(),
                    List.of(), List.of(),
                    "HIGH", "Prevent contradictory outputs from advancing mission state",
                    List.of("mission.approve"), true, true
            ));
        }

        if (deadlineAtRisk) {
            recs.add(new IntelligenceRecommendation(
                    "rec-" + seq++, RecommendationAction.REVISE_PLAN,
                    "Mission deadline at risk; consider parallelizing eligible tasks or reassigning workload",
                    List.of("risk:DEADLINE_AT_RISK"), coord.blockedTasks(), List.of(),
                    "MEDIUM", "Reduce critical path duration via governed plan revision",
                    List.of("mission.revise"), false, true
            ));
        }

        for (Map.Entry<String, String> e : availability.entrySet()) {
            if ("UNAVAILABLE".equalsIgnoreCase(e.getValue())) {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq++, RecommendationAction.REASSIGN,
                        "Assigned agent unavailable: " + e.getKey(),
                        List.of("agent:" + e.getKey()), List.of(), List.of(e.getKey()),
                        "HIGH", "Reassign pending work to healthy eligible agent",
                        List.of("mission.revise"), true, true
                ));
            }
        }

        if (recs.isEmpty()) {
            if ("COMPLETED".equals(coord.overallStatus())) {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq, RecommendationAction.COMPLETE,
                        "All mission tasks completed with no unresolved blockers or conflicts",
                        List.of("mission:" + plan.missionId()), coord.completedTasks(), List.of(),
                        "LOW", "Finalize mission and record validated learning",
                        List.of(), false, false
                ));
            } else {
                recs.add(new IntelligenceRecommendation(
                        "rec-" + seq, RecommendationAction.CONTINUE,
                        "Mission progressing within normal parameters",
                        List.of("mission:" + plan.missionId()), List.of(), List.of(),
                        "LOW", "Continue scheduled DAG execution",
                        List.of(), false, false
                ));
            }
        }

        return recs;
    }

    private PlanVersionSnapshot latestVersion(Long userId, String missionId) {
        List<PlanVersionSnapshot> versions = lifecycleService.listVersions(userId, missionId);
        if (versions.isEmpty()) {
            throw new AgentValidationException("No plan versions found for mission: " + missionId);
        }
        return versions.get(versions.size() - 1);
    }

    private MissionTaskNode findTask(MissionOrganizationPlan plan, String taskKey) {
        if (plan.tasks() == null) return null;
        return plan.tasks().stream().filter(t -> taskKey.equals(t.taskKey())).findFirst().orElse(null);
    }

    private Map<String, Object> redactAndBoundOutputs(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        int used = 0;
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            Object val = e.getValue() instanceof String s
                    ? organizationService.redactSecretsForModel(s)
                    : e.getValue();
            int entryBytes = estimateBytes(val);
            if (used + entryBytes > MAX_CONTEXT_BYTES) {
                out.put("_truncated", true);
                break;
            }
            out.put(e.getKey(), val);
            used += entryBytes;
        }
        return out;
    }

    private int estimateBytes(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj).getBytes(StandardCharsets.UTF_8).length;
        } catch (Exception ex) {
            return 0;
        }
    }

    private void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
    }
}
