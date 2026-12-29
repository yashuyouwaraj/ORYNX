package com.orynx.orchestrator.agent.org;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentMessageEvent;
import com.orynx.orchestrator.agent.AgentMessageRepository;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanVersionSnapshot;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.RevisePlanRequest;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.AgentDefinition;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.AgentRoleType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.DepartmentType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionTaskNode;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.memory.MemoryScope;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Phase 5: Advanced Agent Coordination & Dynamic AI Organizations.
 *
 * <p>Reuses existing {@link AgentRepository}, {@link AgentMessageRepository},
 * {@link OrganizationalMemoryService}, {@link MissionLifecycleService},
 * {@link MissionOrganizationService}, and {@link WorkflowEventRecorder}.
 * Does not create a parallel scheduler, agent registry, or memory store.
 */
@Service
@Slf4j
public class MissionCoordinationService {

    public static final int DEFAULT_MAX_DELEGATION_DEPTH = 3;
    public static final int HARD_MAX_DELEGATION_DEPTH = 5;
    public static final int HARD_MAX_RETRIES = 5;
    private static final long DEFAULT_MEMORY_TTL_SECONDS = 86_400L * 14L;
    private static final Pattern SAFE_KEY = Pattern.compile("[^a-zA-Z0-9._-]");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, Integer> RISK_ORDER = Map.of(
            "LOW", 1,
            "MEDIUM", 2,
            "HIGH", 3,
            "CRITICAL", 4
    );

    private final AgentRepository agentRepository;
    private final AgentMessageRepository agentMessageRepository;
    private final OrganizationalMemoryService memoryService;
    private final MissionLifecycleService lifecycleService;
    private final MissionOrganizationService organizationService;
    private final WorkflowEventRecorder workflowEventRecorder;
    private final OutboxWriter outboxWriter;

    @Autowired(required = false)
    private com.orynx.orchestrator.enterprise.EnterpriseService enterpriseService;

    @Autowired(required = false)
    private com.orynx.orchestrator.workflow.WorkflowRepository workflowRepository;

    @Autowired(required = false)
    private com.orynx.orchestrator.agent.org.persistence.MissionEntityRepository missionEntityRepository;

    // Bounded in-process duplicate guard for non-workflow delegations; workflow delegations use PG ON CONFLICT
    private final Set<String> seenDelegationKeys = ConcurrentHashMap.newKeySet();

    public MissionCoordinationService(
            AgentRepository agentRepository,
            AgentMessageRepository agentMessageRepository,
            OrganizationalMemoryService memoryService,
            MissionLifecycleService lifecycleService,
            MissionOrganizationService organizationService,
            WorkflowEventRecorder workflowEventRecorder
    ) {
        this(agentRepository, agentMessageRepository, memoryService, lifecycleService,
                organizationService, workflowEventRecorder, null);
    }

    @Autowired
    public MissionCoordinationService(
            AgentRepository agentRepository,
            AgentMessageRepository agentMessageRepository,
            OrganizationalMemoryService memoryService,
            MissionLifecycleService lifecycleService,
            MissionOrganizationService organizationService,
            @Autowired(required = false) WorkflowEventRecorder workflowEventRecorder,
            @Autowired(required = false) OutboxWriter outboxWriter
    ) {
        this.agentRepository = agentRepository;
        this.agentMessageRepository = agentMessageRepository;
        this.memoryService = memoryService;
        this.lifecycleService = lifecycleService;
        this.organizationService = organizationService;
        this.workflowEventRecorder = workflowEventRecorder;
        this.outboxWriter = outboxWriter;
    }

    /**
     * Phase 2 & 3: Explainable, capability-gated, workload-aware agent selection.
     * Never fabricates performance metrics when recorded data is absent.
     */
    public AllocationDecision allocateTask(AllocationTaskRequest request) {
        if (request == null || request.taskKey() == null || request.taskKey().isBlank()) {
            throw new AgentValidationException("taskKey is required for allocation");
        }
        List<AgentCandidate> candidates = request.candidates() == null ? List.of() : request.candidates();
        if (candidates.isEmpty()) {
            throw new AgentValidationException("At least one candidate agent is required");
        }

        List<String> requiredCaps = request.requiredCapabilities() == null ? List.of() : request.requiredCapabilities();
        int taskRisk = riskRank(request.riskLevel());

        List<AgentScoreBreakdown> scores = new ArrayList<>();
        AgentScoreBreakdown best = null;
        boolean anyEligibleModelAvailable = false;

        for (AgentCandidate c : candidates) {
            AgentSpecializationProfile p = c.profile();
            if (p == null || p.agentKey() == null || p.agentKey().isBlank()) {
                continue;
            }
            String rejection = checkEligibility(c, requiredCaps, taskRisk, request.requiresReviewer(), request.authorAgentKey());
            if (rejection != null) {
                scores.add(new AgentScoreBreakdown(p.agentKey(), 0.0, 0.0, 0.0, 0.0, 0.0,
                        c.recordedSuccessRate() != null, false, rejection));
                continue;
            }

            if (c.modelAvailable()) {
                anyEligibleModelAvailable = true;
            }

            double capScore = computeCapabilityScore(p.specializedCapabilities(), requiredCaps);
            double roleScore = (request.preferredDepartment() != null && request.preferredDepartment() == p.department()) ? 25.0 : 10.0;
            int maxLoad = Math.max(1, c.maxConcurrentTasks());
            double loadRatio = Math.min(1.0, (double) Math.max(0, c.activeTaskCount()) / maxLoad);
            double workloadScore = (1.0 - loadRatio) * 25.0;

            boolean hasPerf = c.recordedSuccessRate() != null && c.recordedCompletedTasks() != null && c.recordedCompletedTasks() > 0;
            double perfScore = hasPerf ? Math.max(0.0, Math.min(1.0, c.recordedSuccessRate())) * 15.0 : 0.0;
            double modelBonus = c.modelAvailable() ? 5.0 : 0.0;
            double total = capScore + roleScore + workloadScore + perfScore + modelBonus;

            AgentScoreBreakdown breakdown = new AgentScoreBreakdown(
                    p.agentKey(), round2(total), round2(capScore), round2(roleScore),
                    round2(workloadScore), round2(perfScore), hasPerf, true, null
            );
            scores.add(breakdown);
            if (best == null || breakdown.totalScore() > best.totalScore()
                    || (breakdown.totalScore() == best.totalScore() && breakdown.agentKey().compareTo(best.agentKey()) < 0)) {
                best = breakdown;
            }
        }

        if (best == null) {
            throw new AgentValidationException("No eligible agent satisfies capability, availability, and risk constraints for task '" + request.taskKey() + "'");
        }

        String mode = anyEligibleModelAvailable ? "WEIGHTED_CAPABILITY_WORKLOAD" : "DETERMINISTIC_FALLBACK";
        String explanation = String.format(
                "Selected %s (score=%.2f, cap=%.1f, role=%.1f, workload=%.1f, perf=%s)",
                best.agentKey(), best.totalScore(), best.capabilityScore(), best.roleScore(), best.workloadScore(),
                best.performanceDataRecorded() ? String.format("%.1f", best.performanceScore()) : "UNRECORDED"
        );
        return new AllocationDecision(request.missionId(), request.taskKey(), best.agentKey(),
                mode, explanation, scores, !anyEligibleModelAvailable);
    }

    /**
     * Phase 4: Structured, authorized, loop-safe agent-to-agent delegation persisted
     * into existing {@code agent_messages} table when workflowId/executionId are provided.
     */
    @Transactional
    public DelegationRecord delegate(Long userId, DelegationRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null) {
            throw new AgentValidationException("DelegationRequest is required");
        }
        if (request.tenantId() != null && !Objects.equals(request.tenantId(), userId)) {
            throw new UnauthorizedException("Cross-tenant delegation rejected");
        }
        if (isBlank(request.missionId()) || isBlank(request.parentTaskKey()) || isBlank(request.delegatedTaskKey())) {
            throw new AgentValidationException("missionId, parentTaskKey, and delegatedTaskKey are required");
        }
        if (isBlank(request.senderAgentKey()) || isBlank(request.recipientAgentKey())) {
            throw new AgentValidationException("senderAgentKey and recipientAgentKey are required");
        }
        if (request.senderAgentKey().trim().equalsIgnoreCase(request.recipientAgentKey().trim())) {
            return rejectedDelegation(request, "Self-delegation loop blocked");
        }
        verifyDelegationOrgContext(userId, request.missionId(), request.workflowId(), null, true);

        int maxDepth = request.maxDelegationDepth() > 0
                ? Math.min(request.maxDelegationDepth(), HARD_MAX_DELEGATION_DEPTH)
                : DEFAULT_MAX_DELEGATION_DEPTH;
        if (request.delegationDepth() >= maxDepth) {
            return rejectedDelegation(request, "Maximum delegation depth reached (" + maxDepth + ")");
        }

        int maxRetries = Math.max(0, Math.min(request.maxRetries(), HARD_MAX_RETRIES));
        if (request.attemptCount() > maxRetries) {
            return rejectedDelegation(request, "Bounded delegation retries exhausted (" + maxRetries + ")");
        }

        long now = System.currentTimeMillis();
        if (request.deadlineEpochMs() > 0 && now > request.deadlineEpochMs()) {
            return rejectedDelegation(request, "Delegation deadline already exceeded");
        }

        // Verify both sender and recipient belong to this tenant and are ACTIVE
        Agent sender = agentRepository.findByUserIdAndAgentKey(userId, request.senderAgentKey().trim())
                .orElse(null);
        Agent recipient = agentRepository.findByUserIdAndAgentKey(userId, request.recipientAgentKey().trim())
                .orElse(null);
        if (sender == null || recipient == null) {
            throw new UnauthorizedException("Cross-tenant or unknown agent in delegation");
        }
        if (sender.getStatus() != AgentStatus.ACTIVE || recipient.getStatus() != AgentStatus.ACTIVE) {
            return rejectedDelegation(request, "Sender or recipient agent is not ACTIVE");
        }

        // Verify recipient holds all required capabilities when an allowlist is configured
        if (request.requiredCapabilities() != null && !request.requiredCapabilities().isEmpty()) {
            Set<String> recipientCaps = parseCapabilitiesJson(recipient.getAllowedCapabilitiesJson());
            if (!recipientCaps.isEmpty()) {
                for (String reqCap : request.requiredCapabilities()) {
                    if (!recipientCaps.contains(reqCap)) {
                        return rejectedDelegation(request, "Recipient lacks required capability: " + reqCap);
                    }
                }
            }
        }

        DelegationMessageType msgType = request.messageType() != null ? request.messageType() : DelegationMessageType.DELEGATE;
        String idempotencyKey = buildDelegationIdempotencyKey(request, msgType);

        boolean persisted = false;
        if (request.workflowId() != null && request.executionId() != null) {
            String payloadJson = serializeSafe(request.payload());
            int inserted = agentMessageRepository.insertIfAbsent(
                    userId,
                    request.workflowId(),
                    request.executionId(),
                    1L,
                    sender.getAgentKey(),
                    recipient.getAgentKey(),
                    request.parentTaskKey().trim(),
                    request.delegatedTaskKey().trim(),
                    msgType.name(),
                    payloadJson,
                    request.correlationId(),
                    idempotencyKey,
                    now
            );
            if (inserted == 0) {
                return rejectedDelegation(request, "Duplicate delegation blocked (idempotencyKey=" + idempotencyKey + ")");
            }
            persisted = true;
            enqueueAgentMessageOutboxEvent(userId, request, sender.getAgentKey(), recipient.getAgentKey(),
                    msgType, payloadJson, idempotencyKey, now);
        } else {
            if (!seenDelegationKeys.add(idempotencyKey)) {
                return rejectedDelegation(request, "Duplicate delegation blocked (idempotencyKey=" + idempotencyKey + ")");
            }
            if (seenDelegationKeys.size() > 10_000) {
                seenDelegationKeys.clear();
            }
        }

        recordBestEffortTimelineEvent(request, msgType, idempotencyKey, now);

        return new DelegationRecord(
                true, idempotencyKey, request.missionId(), request.workflowId(), request.executionId(),
                request.parentTaskKey(), request.delegatedTaskKey(), sender.getAgentKey(), recipient.getAgentKey(),
                msgType, request.delegationDepth() + 1, maxDepth, request.deadlineEpochMs(),
                request.correlationId(), "Delegation authorized and recorded", persisted, now
        );
    }

    private void enqueueAgentMessageOutboxEvent(
            Long userId,
            DelegationRequest request,
            String senderAgentKey,
            String recipientAgentKey,
            DelegationMessageType msgType,
            String payloadJson,
            String idempotencyKey,
            long now
    ) {
        if (outboxWriter == null || !outboxWriter.isWriteEnabled()) {
            return;
        }
        AgentMessageEvent event = AgentMessageEvent.builder()
                .eventId("agent-msg:" + idempotencyKey)
                .userId(userId)
                .workflowId(request.workflowId())
                .executionId(request.executionId())
                .generation(1L)
                .fromAgentKey(senderAgentKey)
                .toAgentKey(recipientAgentKey)
                .sourceTaskKey(request.parentTaskKey().trim())
                .targetTaskKey(request.delegatedTaskKey().trim())
                .messageType(msgType.name())
                .payloadJson(payloadJson)
                .correlationId(request.correlationId())
                .idempotencyKey(idempotencyKey)
                .timestamp(now)
                .build();
        outboxWriter.enqueue(
                event.getEventId(),
                request.workflowId(),
                OutboxWriter.AGGREGATE_TYPE_AGENT_MESSAGE,
                "agent-exec:" + request.executionId(),
                String.valueOf(request.executionId()),
                AgentMessageEvent.EVENT_TYPE,
                AgentMessageEvent.TOPIC,
                event
        );
    }

    /**
     * Reads tenant-scoped persisted delegation messages from existing {@code agent_messages}.
     */
    @Transactional(readOnly = true)
    public List<DelegationRecord> listDelegations(Long userId, String missionId, Long workflowId, Long executionId) {
        return listDelegations(userId, missionId, workflowId, executionId, null);
    }

    @Transactional(readOnly = true)
    public List<DelegationRecord> listDelegations(Long userId, String missionId, Long workflowId, Long executionId, String orgKey) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (workflowId == null || executionId == null) {
            return List.of();
        }
        verifyDelegationOrgContext(userId, missionId, workflowId, orgKey, true);
        return agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(executionId, workflowId, userId)
                .stream()
                .map(msg -> {
                    DelegationMessageType type;
                    try {
                        type = DelegationMessageType.valueOf(msg.getMessageType());
                    } catch (Exception ex) {
                        type = DelegationMessageType.STATUS;
                    }
                    return new DelegationRecord(
                            true,
                            msg.getIdempotencyKey(),
                            missionId,
                            msg.getWorkflowId(),
                            msg.getExecutionId(),
                            msg.getSourceTaskKey(),
                            msg.getTargetTaskKey(),
                            msg.getFromAgentKey(),
                            msg.getToAgentKey(),
                            type,
                            1,
                            DEFAULT_MAX_DELEGATION_DEPTH,
                            0L,
                            msg.getCorrelationId(),
                            "Persisted in agent_messages",
                            true,
                            msg.getCreatedAt()
                    );
                })
                .toList();
    }

    private void verifyDelegationOrgContext(
            Long userId,
            String missionId,
            Long workflowId,
            String requestedOrgKey,
            boolean requireActiveOrg
    ) {
        Long wfOrgId = null;
        if (workflowId != null && workflowRepository != null) {
            var wf = workflowRepository.findById(workflowId)
                    .orElseThrow(() -> new UnauthorizedException("Workflow not found or inaccessible: " + workflowId));
            if (!Objects.equals(wf.getUserId(), userId)) {
                throw new UnauthorizedException("Cross-tenant workflow access denied for workflowId=" + workflowId);
            }
            wfOrgId = wf.getOrgRefId();
        }
        Long missionOrgId = null;
        if (!isBlank(missionId) && missionEntityRepository != null) {
            var missionOpt = missionEntityRepository.findByMissionId(missionId);
            if (missionOpt.isPresent()) {
                var m = missionOpt.get();
                if (!Objects.equals(m.getUserId(), userId)) {
                    throw new UnauthorizedException("Cross-tenant mission access denied for missionId=" + missionId);
                }
                missionOrgId = m.getOrgRefId();
            }
        }
        if (wfOrgId != null && missionOrgId != null && !Objects.equals(wfOrgId, missionOrgId)) {
            throw new UnauthorizedException("Cross-organization mission/workflow mismatch denied");
        }
        Long effectiveOrgId = wfOrgId != null ? wfOrgId : missionOrgId;
        if (enterpriseService == null) {
            return;
        }
        if (effectiveOrgId != null) {
            enterpriseService.verifyOrgAccess(userId, effectiveOrgId, requireActiveOrg);
        }
        var scope = enterpriseService.resolveListScope(userId, requestedOrgKey);
        if (scope.filterByOrgs()) {
            if (effectiveOrgId == null || !scope.orgRefIds().contains(effectiveOrgId)) {
                throw new UnauthorizedException("Delegation outside authorized organization scope");
            }
        }
    }

    /**
     * Phase 5: Coordinator agent assessment. Identifies blocked/failed tasks, workload skew,
     * reassignment options, and plan revision recommendations — NEVER authorizes sensitive actions.
     */
    public CoordinatorAssessment assessMission(CoordinatorAssessmentRequest request) {
        if (request == null || request.plan() == null) {
            throw new AgentValidationException("CoordinatorAssessmentRequest with plan is required");
        }
        MissionOrganizationPlan plan = request.plan();
        Map<String, String> statuses = request.taskStatuses() != null ? request.taskStatuses() : Map.of();
        Map<String, String> availability = request.agentAvailability() != null ? request.agentAvailability() : Map.of();
        Set<String> pendingApprovals = request.pendingApprovalTaskKeys() != null ? request.pendingApprovalTaskKeys() : Set.of();

        List<String> blocked = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> completed = new ArrayList<>();
        Map<String, Integer> workload = new LinkedHashMap<>();
        List<CoordinatorRecommendation> recommendations = new ArrayList<>();
        boolean planRevisionRecommended = false;

        for (MissionTaskNode t : plan.tasks()) {
            String st = statuses.getOrDefault(t.taskKey(), "PENDING").toUpperCase(Locale.ROOT);
            if ("COMPLETED".equals(st)) {
                completed.add(t.taskKey());
                continue;
            }
            if ("FAILED".equals(st) || "REJECTED".equals(st)) {
                failed.add(t.taskKey());
                if (t.fallbackAgentKey() != null && !t.fallbackAgentKey().isBlank()) {
                    recommendations.add(new CoordinatorRecommendation(
                            "REQUEST_REASSIGNMENT", t.taskKey(), t.fallbackAgentKey(),
                            "Task failed; recommend governed reassignment to fallback agent", true
                    ));
                } else {
                    recommendations.add(new CoordinatorRecommendation(
                            "ESCALATE_FAILURE", t.taskKey(), null,
                            "Task failed with no fallback agent; escalate for human decision", true
                    ));
                }
                planRevisionRecommended = true;
                continue;
            }
            if ("RUNNING".equals(st) || "PENDING".equals(st) || "QUEUED".equals(st)) {
                workload.merge(t.assignedAgentKey(), 1, Integer::sum);
            }
            boolean depFailed = t.dependsOn() != null && t.dependsOn().stream()
                    .anyMatch(d -> {
                        String ds = statuses.getOrDefault(d, "PENDING").toUpperCase(Locale.ROOT);
                        return "FAILED".equals(ds) || "REJECTED".equals(ds);
                    });
            boolean agentDown = "UNAVAILABLE".equalsIgnoreCase(availability.get(t.assignedAgentKey()));
            if (depFailed || agentDown || pendingApprovals.contains(t.taskKey())) {
                blocked.add(t.taskKey());
                if (agentDown) {
                    recommendations.add(new CoordinatorRecommendation(
                            "REQUEST_REASSIGNMENT", t.taskKey(), t.fallbackAgentKey(),
                            "Assigned agent unavailable: " + t.assignedAgentKey(), true
                    ));
                    planRevisionRecommended = true;
                } else if (depFailed) {
                    recommendations.add(new CoordinatorRecommendation(
                            "INVESTIGATE_DEPENDENCY", t.taskKey(), null,
                            "Blocked by upstream failed dependency", false
                    ));
                } else {
                    recommendations.add(new CoordinatorRecommendation(
                            "AWAIT_HUMAN_APPROVAL", t.taskKey(), null,
                            "Blocked pending explicit human approval", true
                    ));
                }
            }
        }

        if (request.activeConflictIds() != null && !request.activeConflictIds().isEmpty()) {
            planRevisionRecommended = true;
            recommendations.add(new CoordinatorRecommendation(
                    "ESCALATE_CONFLICTS", null, null,
                    "Active unresolved conflicts require review/escalation: " + request.activeConflictIds(), true
            ));
        }

        String overall;
        if (!failed.isEmpty()) overall = "AT_RISK";
        else if (!pendingApprovals.isEmpty()) overall = "AWAITING_APPROVAL";
        else if (!blocked.isEmpty()) overall = "BLOCKED";
        else if (completed.size() == plan.tasks().size()) overall = "COMPLETED";
        else overall = "IN_PROGRESS";

        return new CoordinatorAssessment(
                request.missionId(), overall, blocked, failed, completed, workload,
                recommendations, planRevisionRecommended, false, System.currentTimeMillis()
        );
    }

    /**
     * Phase 6: Independent peer review. Enforces reviewer != author, validates explicit
     * acceptance criteria against real output, and escalates on disagreement or retry exhaustion.
     */
    public PeerReviewResult evaluatePeerReview(Long userId, PeerReviewRequest request) {
        PeerReviewResult result = evaluatePeerReview(request);
        if (lifecycleService != null && userId != null && request != null && !isBlank(request.missionId())) {
            lifecycleService.recordExternalAuditIfPresent(
                    userId,
                    request.missionId(),
                    "PEER_REVIEW_" + result.decision(),
                    result.rationale(),
                    null
            );
        }
        return result;
    }

    public PeerReviewResult evaluatePeerReview(PeerReviewRequest request) {
        if (request == null || isBlank(request.taskKey()) || isBlank(request.authorAgentKey()) || isBlank(request.reviewerAgentKey())) {
            throw new AgentValidationException("taskKey, authorAgentKey, and reviewerAgentKey are required");
        }
        if (request.authorAgentKey().trim().equalsIgnoreCase(request.reviewerAgentKey().trim())) {
            return new PeerReviewResult(
                    false, "SELF_REVIEW_REJECTED", request.taskKey(),
                    request.authorAgentKey(), request.reviewerAgentKey(),
                    List.of("reviewer_independence"), false, false, true, null,
                    "Author agent cannot review or approve its own task output"
            );
        }
        if (request.reviewerDisagreement()) {
            return new PeerReviewResult(
                    false, "ESCALATE_DISAGREEMENT", request.taskKey(),
                    request.authorAgentKey(), request.reviewerAgentKey(),
                    List.of("reviewer_consensus"), false, false, true, null,
                    "Reviewers disagree; escalated to human operator"
            );
        }

        List<String> criteria = request.acceptanceCriteria() == null ? List.of() : request.acceptanceCriteria();
        Map<String, Object> output = request.taskOutput() == null ? Map.of() : request.taskOutput();
        Set<String> satisfiedSet = new HashSet<>();
        Object rawSatisfied = output.get("criteriaSatisfied");
        if (rawSatisfied instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    satisfiedSet.add(String.valueOf(item).trim());
                }
            }
        }
        List<String> failed = new ArrayList<>();
        for (String c : criteria) {
            Object val = output.get(c);
            if (Boolean.FALSE.equals(val) || (val instanceof String s && s.isBlank())) {
                failed.add(c);
            } else if (val == null && !satisfiedSet.contains(c)) {
                failed.add(c);
            }
        }
        if (output.isEmpty()) {
            failed.add("output_payload_missing");
        }

        if (failed.isEmpty()) {
            return new PeerReviewResult(
                    true, "APPROVED", request.taskKey(),
                    request.authorAgentKey(), request.reviewerAgentKey(),
                    List.of(), false, false, false, null,
                    "Independent reviewer verified all acceptance criteria"
            );
        }

        int maxRetries = Math.max(0, Math.min(request.maxRetries(), HARD_MAX_RETRIES));
        if (request.attemptCount() < maxRetries) {
            return new PeerReviewResult(
                    false, "REWORK_REQUESTED", request.taskKey(),
                    request.authorAgentKey(), request.reviewerAgentKey(),
                    failed, true, false, false, null,
                    "Reviewer rejected output; rework requested for missing criteria: " + String.join(", ", failed)
            );
        }
        if (!isBlank(request.fallbackAgentKey())) {
            return new PeerReviewResult(
                    false, "REASSIGN_RECOMMENDED", request.taskKey(),
                    request.authorAgentKey(), request.reviewerAgentKey(),
                    failed, false, true, false, request.fallbackAgentKey(),
                    "Bounded rework exhausted; recommend reassignment to " + request.fallbackAgentKey()
            );
        }
        return new PeerReviewResult(
                false, "ESCALATE_HUMAN", request.taskKey(),
                request.authorAgentKey(), request.reviewerAgentKey(),
                failed, false, false, true, null,
                "Bounded review failures exhausted; escalated to human operator"
        );
    }

    /**
     * Phase 7: Writes typed shared context into existing {@link OrganizationalMemoryService}
     * with secret redaction, mission isolation, and validation-gate enforcement.
     */
    @Transactional
    public SharedContextWriteResponse writeSharedContext(Long userId, SharedContextWriteRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null || isBlank(request.missionId()) || isBlank(request.contextKey()) || request.knowledgeType() == null) {
            throw new AgentValidationException("missionId, contextKey, and knowledgeType are required");
        }
        if (request.knowledgeType() == MemoryKnowledgeType.VALIDATED_FINDING
                && (!request.validatedByReviewer() || request.evidenceRefs() == null || request.evidenceRefs().isEmpty())) {
            return new SharedContextWriteResponse(false, null, null, null, request.knowledgeType(),
                    "VALIDATED_FINDING requires reviewer validation and at least one evidence reference");
        }

        MemoryScope scope = request.workflowId() != null ? MemoryScope.WORKFLOW : MemoryScope.ORG;
        String scopeKey = request.workflowId() != null ? String.valueOf(request.workflowId()) : "org-missions";
        String safeMission = SAFE_KEY.matcher(request.missionId().trim().toLowerCase(Locale.ROOT)).replaceAll("-");
        String safeCtx = SAFE_KEY.matcher(request.contextKey().trim().toLowerCase(Locale.ROOT)).replaceAll("-");
        String memoryKey = truncate("m-" + safeMission + "-" + safeCtx, 128);

        Map<String, Object> sanitizedContent = redactMapValues(request.content());
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("missionId", request.missionId());
        envelope.put("knowledgeType", request.knowledgeType().name());
        envelope.put("department", request.department() != null ? request.department().name() : "OPERATIONS");
        envelope.put("validatedByReviewer", request.validatedByReviewer());
        envelope.put("evidenceRefs", request.evidenceRefs() != null ? request.evidenceRefs() : List.of());
        envelope.put("content", sanitizedContent);

        long ttl = (request.ttlSeconds() != null && request.ttlSeconds() > 0)
                ? Math.min(request.ttlSeconds(), 86_400L * 90L)
                : DEFAULT_MEMORY_TTL_SECONDS;

        List<String> tags = new ArrayList<>();
        tags.add("mission-shared");
        tags.add(request.knowledgeType().name().toLowerCase(Locale.ROOT));
        if (request.department() != null) {
            tags.add(request.department().name().toLowerCase(Locale.ROOT));
        }

        memoryService.upsertForUser(userId, UpsertMemoryRequest.builder()
                .scope(scope)
                .scopeKey(scopeKey)
                .memoryKey(memoryKey)
                .value(envelope)
                .tags(tags)
                .sourceAgentKey(request.sourceAgentKey())
                .ttlSeconds(ttl)
                .build());

        return new SharedContextWriteResponse(true, scope.name(), scopeKey, memoryKey,
                request.knowledgeType(), "Shared context stored cleanly");
    }

    /**
     * Phase 8: Classifies and routes conflicts deterministically.
     * Never allows an LLM to silently resolve authorization, governance, or high-risk conflicts.
     */
    public ConflictResolutionDecision resolveConflict(ConflictReportRequest request) {
        if (request == null || request.conflictType() == null || isBlank(request.missionId())) {
            throw new AgentValidationException("missionId and conflictType are required");
        }
        ConflictSeverity severity = request.severity() != null ? request.severity() : ConflictSeverity.MEDIUM;
        Set<String> keysCompared = new LinkedHashSet<>();
        if (request.evidenceA() != null) keysCompared.addAll(request.evidenceA().keySet());
        if (request.evidenceB() != null) keysCompared.addAll(request.evidenceB().keySet());

        boolean mustEscalateHuman = request.involvesGovernanceOrAuth()
                || severity == ConflictSeverity.HIGH
                || severity == ConflictSeverity.CRITICAL
                || request.conflictType() == ConflictType.CAPABILITY_MISMATCH;

        String route;
        String rationale;
        if (mustEscalateHuman) {
            route = "HUMAN_ESCALATION";
            rationale = "High-risk, capability, or governance/auth conflict requires explicit human resolution";
        } else if (request.conflictType() == ConflictType.CONTRADICTORY_FINDINGS
                || request.conflictType() == ConflictType.COMPLETION_DISAGREEMENT) {
            route = "INDEPENDENT_REVIEW";
            rationale = "Route conflicting outputs to independent Reviewer Agent for evidence-based assessment";
        } else {
            route = "COORDINATOR_ESCALATION";
            rationale = "Escalate operational conflict to Coordinator Agent for governed reassignment or retry";
        }

        return new ConflictResolutionDecision(
                "cnf-" + UUID.randomUUID().toString().substring(0, 8),
                request.missionId(), request.taskKey(), request.conflictType(), severity,
                route, mustEscalateHuman, false, rationale, new ArrayList<>(keysCompared),
                System.currentTimeMillis()
        );
    }

    /**
     * Phase 9: Adaptive organization mutation routed STRICTLY through Phase 4
     * {@link MissionLifecycleService#revisePlan} so approved plans are never silently mutated.
     */
    @Transactional
    public AdaptiveOrgChangeResult adaptOrganization(Long userId, String missionId, AdaptiveOrgChangeRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null || request.changeType() == null) {
            throw new AgentValidationException("AdaptiveOrgChangeRequest with changeType is required");
        }
        List<PlanVersionSnapshot> versions = lifecycleService.listVersions(userId, missionId);
        if (versions.isEmpty()) {
            throw new AgentValidationException("No existing plan versions found for mission: " + missionId);
        }
        PlanVersionSnapshot latest = versions.get(versions.size() - 1);
        MissionOrganizationPlan current = latest.plan();

        Set<String> completed = request.completedTaskKeys() != null ? request.completedTaskKeys() : Set.of();
        Set<String> running = request.runningTaskKeys() != null ? request.runningTaskKeys() : Set.of();

        List<AgentDefinition> agents = new ArrayList<>(current.agents() != null ? current.agents() : List.of());
        List<MissionTaskNode> tasks = new ArrayList<>(current.tasks() != null ? current.tasks() : List.of());
        List<DepartmentType> depts = new ArrayList<>(current.departments() != null ? current.departments() : List.of());

        switch (request.changeType()) {
            case ADD_AGENT, ADD_SPECIALIST_REVIEWER -> {
                if (request.agentToAdd() == null || isBlank(request.agentToAdd().agentKey())) {
                    throw new AgentValidationException("agentToAdd is required for " + request.changeType());
                }
                if (agents.stream().anyMatch(a -> a.agentKey().equals(request.agentToAdd().agentKey()))) {
                    return new AdaptiveOrgChangeResult(false, request.changeType(), latest.version(), false,
                            "Agent already exists in organization: " + request.agentToAdd().agentKey());
                }
                agents.add(request.agentToAdd());
                if (request.agentToAdd().department() != null && !depts.contains(request.agentToAdd().department())) {
                    depts.add(request.agentToAdd().department());
                }
            }
            case REMOVE_UNASSIGNED_AGENT -> {
                if (isBlank(request.agentKeyToRemove())) {
                    throw new AgentValidationException("agentKeyToRemove is required");
                }
                boolean assigned = tasks.stream().anyMatch(t -> request.agentKeyToRemove().equals(t.assignedAgentKey()));
                if (assigned) {
                    return new AdaptiveOrgChangeResult(false, request.changeType(), latest.version(), false,
                            "Cannot remove agent with active task assignments: " + request.agentKeyToRemove());
                }
                agents.removeIf(a -> request.agentKeyToRemove().equals(a.agentKey()));
            }
            case REASSIGN_TASK -> {
                if (isBlank(request.taskKey()) || isBlank(request.newAssignedAgentKey())) {
                    throw new AgentValidationException("taskKey and newAssignedAgentKey are required");
                }
                if (completed.contains(request.taskKey()) || running.contains(request.taskKey())) {
                    return new AdaptiveOrgChangeResult(false, request.changeType(), latest.version(), false,
                            "Cannot reassign completed or running task: " + request.taskKey());
                }
                boolean found = false;
                for (int i = 0; i < tasks.size(); i++) {
                    MissionTaskNode t = tasks.get(i);
                    if (t.taskKey().equals(request.taskKey())) {
                        tasks.set(i, new MissionTaskNode(
                                t.taskKey(), t.name(), t.department(), request.newAssignedAgentKey(),
                                t.dependsOn(), t.wave(), t.requiresApproval(), t.approvalCategory(),
                                t.acceptanceCriteria(), t.maxRetries(), t.escalateOnFailure(), t.fallbackAgentKey()
                        ));
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    throw new AgentValidationException("Task not found in mission plan: " + request.taskKey());
                }
            }
            case UPDATE_DEPARTMENT -> {
                if (isBlank(request.taskKey()) || request.newDepartment() == null) {
                    throw new AgentValidationException("taskKey and newDepartment are required");
                }
                if (completed.contains(request.taskKey())) {
                    return new AdaptiveOrgChangeResult(false, request.changeType(), latest.version(), false,
                            "Cannot change department of completed task: " + request.taskKey());
                }
                for (int i = 0; i < tasks.size(); i++) {
                    MissionTaskNode t = tasks.get(i);
                    if (t.taskKey().equals(request.taskKey())) {
                        tasks.set(i, new MissionTaskNode(
                                t.taskKey(), t.name(), request.newDepartment(), t.assignedAgentKey(),
                                t.dependsOn(), t.wave(), t.requiresApproval(), t.approvalCategory(),
                                t.acceptanceCriteria(), t.maxRetries(), t.escalateOnFailure(), t.fallbackAgentKey()
                        ));
                        if (!depts.contains(request.newDepartment())) {
                            depts.add(request.newDepartment());
                        }
                        break;
                    }
                }
            }
        }

        MissionOrganizationPlan revisedPlan = new MissionOrganizationPlan(
                current.missionId(), current.goal(), current.complexity(), depts, agents, tasks,
                current.communicationEdges(), current.approvalCheckpoints(), current.completionCriteria(),
                current.parallelWaves(), current.maxCommunicationHops(), current.observability()
        );
        organizationService.validatePlanDag(revisedPlan);

        PlanVersionSnapshot newVersion = lifecycleService.revisePlan(userId, missionId, new RevisePlanRequest(
                revisedPlan,
                request.reason() != null ? request.reason() : "Adaptive org change: " + request.changeType(),
                completed,
                running,
                request.correlationId()
        ));
        var diff = lifecycleService.compareVersions(userId, missionId, latest.version(), newVersion.version());
        return new AdaptiveOrgChangeResult(true, request.changeType(), newVersion.version(),
                diff.requiresReapproval(), "Revised plan v" + newVersion.version() + " via MissionLifecycleService");
    }

    private String checkEligibility(AgentCandidate c, List<String> requiredCaps, int taskRisk, boolean requiresReviewer, String authorAgentKey) {
        AgentSpecializationProfile p = c.profile();
        if (!c.available()) return "Agent unavailable";
        if (c.activeTaskCount() >= Math.max(1, c.maxConcurrentTasks())) return "Agent at max concurrent workload";
        if (requiresReviewer) {
            if (!p.canReview()) return "Agent lacks reviewer permission";
            if (!isBlank(authorAgentKey) && authorAgentKey.equalsIgnoreCase(p.agentKey())) {
                return "Author agent cannot review its own task";
            }
        }
        if (taskRisk > riskRank(p.maxRiskLevel())) return "Task risk exceeds agent maxRiskLevel";
        if (!requiredCaps.isEmpty()) {
            Set<String> caps = p.specializedCapabilities() == null ? Set.of() : new HashSet<>(p.specializedCapabilities());
            for (String rc : requiredCaps) {
                if (!caps.contains(rc)) return "Missing required capability: " + rc;
            }
        }
        return null;
    }

    private static double computeCapabilityScore(List<String> agentCaps, List<String> requiredCaps) {
        if (requiredCaps == null || requiredCaps.isEmpty()) return 20.0;
        if (agentCaps == null || agentCaps.isEmpty()) return 0.0;
        Set<String> set = new HashSet<>(agentCaps);
        long matched = requiredCaps.stream().filter(set::contains).count();
        return ((double) matched / requiredCaps.size()) * 30.0;
    }

    private static int riskRank(String raw) {
        if (raw == null || raw.isBlank()) return 2;
        return RISK_ORDER.getOrDefault(raw.trim().toUpperCase(Locale.ROOT), 2);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * Generates a fixed-length (68-char) deterministic delegation idempotency key
     * using SHA-256 over unit-separator delimited canonical request fields:
     * {@code missionId, workflowId, executionId, parentTaskKey, delegatedTaskKey,
     * senderAgentKey, recipientAgentKey, messageType, attemptCount}.
     * Fits within {@code agent_messages.idempotency_key VARCHAR(255)},
     * {@code orchestrator_outbox_events.event_id VARCHAR(128)} (with {@code "agent-msg:"} prefix = 78 chars),
     * and {@code execution_events.event_id VARCHAR(255)} (with {@code "dlg:"} prefix = 72 chars)
     * without silent truncation or collisions across distinct logical requests.
     */
    private static String buildDelegationIdempotencyKey(DelegationRequest req, DelegationMessageType type) {
        String canonical = String.join("\u001f",
                req.missionId().trim(),
                req.workflowId() != null ? String.valueOf(req.workflowId()) : "",
                req.executionId() != null ? String.valueOf(req.executionId()) : "",
                req.parentTaskKey().trim(),
                req.delegatedTaskKey().trim(),
                req.senderAgentKey().trim(),
                req.recipientAgentKey().trim(),
                type.name(),
                String.valueOf(req.attemptCount())
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(68);
            hex.append("dlg:");
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private DelegationRecord rejectedDelegation(DelegationRequest req, String reason) {
        return new DelegationRecord(
                false, buildDelegationIdempotencyKey(req, req.messageType() != null ? req.messageType() : DelegationMessageType.DELEGATE),
                req.missionId(), req.workflowId(), req.executionId(), req.parentTaskKey(), req.delegatedTaskKey(),
                req.senderAgentKey(), req.recipientAgentKey(),
                req.messageType() != null ? req.messageType() : DelegationMessageType.DELEGATE,
                req.delegationDepth(), req.maxDelegationDepth() > 0 ? req.maxDelegationDepth() : DEFAULT_MAX_DELEGATION_DEPTH,
                req.deadlineEpochMs(), req.correlationId(), reason, false, System.currentTimeMillis()
        );
    }

    private void recordBestEffortTimelineEvent(DelegationRequest req, DelegationMessageType msgType, String idempotencyKey, long now) {
        if (workflowEventRecorder == null || req.workflowId() == null || req.executionId() == null) {
            return;
        }
        try {
            workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(req.workflowId())
                    .executionId(req.executionId())
                    .generation(1L)
                    .taskName(req.parentTaskKey() + " -> " + req.delegatedTaskKey())
                    .status(msgType.name())
                    .timestamp(now)
                    .eventId("dlg:" + idempotencyKey)
                    .eventType("AGENT_DELEGATION")
                    .eventCategory("EXECUTION")
                    .sourceService("orchestrator-service")
                    .actorType("AGENT")
                    .actorId("agent:" + req.senderAgentKey())
                    .previousState(req.senderAgentKey())
                    .newState(req.recipientAgentKey())
                    .outcome("INFO")
                    .correlationId(req.correlationId())
                    .message("Agent delegation " + msgType.name() + ": " + req.senderAgentKey() + " -> " + req.recipientAgentKey())
                    .build());
        } catch (Exception ex) {
            log.warn("Best-effort delegation timeline event failed for {}: {}", idempotencyKey, ex.getMessage());
        }
    }

    private Map<String, Object> redactMapValues(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String key = e.getKey();
            Object val = e.getValue();
            if (val instanceof String s) {
                out.put(key, organizationService.redactSecretsForModel(s));
            } else {
                out.put(key, val);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Set<String> parseCapabilitiesJson(String json) {
        if (isBlank(json)) return Set.of();
        try {
            List<String> list = MAPPER.readValue(json, List.class);
            Set<String> out = new HashSet<>();
            for (Object o : list) {
                if (o != null) out.add(o.toString().trim());
            }
            return out;
        } catch (Exception ex) {
            return Set.of();
        }
    }

    private String serializeSafe(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) return "{}";
        try {
            return MAPPER.writeValueAsString(redactMapValues(payload));
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
