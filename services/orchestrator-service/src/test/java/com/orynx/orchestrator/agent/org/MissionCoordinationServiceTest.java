package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentMessageRepository;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanDiffResult;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanVersionSnapshot;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.RevisePlanRequest;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MissionCoordinationServiceTest {

    private AgentRepository agentRepo;
    private AgentMessageRepository messageRepo;
    private OrganizationalMemoryService memoryService;
    private MissionLifecycleService lifecycleService;
    private MissionOrganizationService orgService;
    private WorkflowEventRecorder eventRecorder;
    private MissionCoordinationService service;

    @BeforeEach
    void setUp() {
        agentRepo = mock(AgentRepository.class);
        messageRepo = mock(AgentMessageRepository.class);
        memoryService = mock(OrganizationalMemoryService.class);
        lifecycleService = mock(MissionLifecycleService.class);
        orgService = mock(MissionOrganizationService.class);
        eventRecorder = mock(WorkflowEventRecorder.class);

        when(orgService.redactSecretsForModel(anyString())).thenAnswer(inv -> {
            String s = inv.getArgument(0);
            return s.replaceAll("(?i)Bearer\\s+\\S+", "[REDACTED]");
        });

        service = new MissionCoordinationService(
                agentRepo, messageRepo, memoryService, lifecycleService, orgService, eventRecorder
        );
    }

    private Agent activeAgent(Long userId, String key, String role, String capsJson) {
        return Agent.builder()
                .id(1L)
                .userId(userId)
                .agentKey(key)
                .displayName(key)
                .role(role)
                .status(AgentStatus.ACTIVE)
                .allowedCapabilitiesJson(capsJson)
                .build();
    }

    private AgentSpecializationProfile profile(String key, DepartmentType dept, AgentRoleType role, List<String> caps, boolean canReview, String maxRisk) {
        return new AgentSpecializationProfile(
                key, dept, role, caps, List.of("bounded"), List.of(),
                Map.of(), Map.of(), true, true, canReview, maxRisk, "meta/llama-3.1-8b-instruct", Map.of()
        );
    }

    @Test
    void allocatesByCapabilityWorkloadAndDeterministicFallbackWithoutFakeMetrics() {
        AgentCandidate overloaded = new AgentCandidate(
                profile("eng-busy", DepartmentType.ENGINEERING, AgentRoleType.ENGINEER, List.of("engineering.execute"), false, "HIGH"),
                3, 4, true, false, null, null, null
        );
        AgentCandidate idle = new AgentCandidate(
                profile("eng-idle", DepartmentType.ENGINEERING, AgentRoleType.ENGINEER, List.of("engineering.execute"), false, "HIGH"),
                0, 4, true, false, null, null, null
        );
        AgentCandidate missingCap = new AgentCandidate(
                profile("res-1", DepartmentType.RESEARCH, AgentRoleType.RESEARCHER, List.of("knowledge.read"), false, "LOW"),
                0, 4, true, true, 0.99, 50, null
        );

        AllocationDecision decision = service.allocateTask(new AllocationTaskRequest(
                "m-1", "t-build", DepartmentType.ENGINEERING, List.of("engineering.execute"),
                "STANDARD", "MEDIUM", false, null, List.of(overloaded, idle, missingCap)
        ));

        assertEquals("eng-idle", decision.selectedAgentKey());
        assertTrue(decision.deterministicFallbackUsed());
        assertEquals("DETERMINISTIC_FALLBACK", decision.selectionMode());
        assertTrue(decision.explanation().contains("UNRECORDED"));
        AgentScoreBreakdown rejected = decision.candidateScores().stream()
                .filter(s -> s.agentKey().equals("res-1")).findFirst().orElseThrow();
        assertFalse(rejected.eligible());
    }

    @Test
    void enforcesReviewerIndependenceInAllocationAndPeerReview() {
        AgentCandidate author = new AgentCandidate(
                profile("eng-1", DepartmentType.ENGINEERING, AgentRoleType.ENGINEER, List.of("quality.review"), true, "HIGH"),
                0, 2, true, true, null, null, null
        );
        assertThrows(AgentValidationException.class, () -> service.allocateTask(new AllocationTaskRequest(
                "m-1", "t-review", DepartmentType.QUALITY_ASSURANCE, List.of("quality.review"),
                "STANDARD", "MEDIUM", true, "eng-1", List.of(author)
        )));

        PeerReviewResult selfReview = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "t-1", "eng-1", "eng-1", Map.of("checks_passed", true),
                List.of("checks_passed"), 0, 2, null, false
        ));
        assertFalse(selfReview.approved());
        assertEquals("SELF_REVIEW_REJECTED", selfReview.decision());
        assertTrue(selfReview.escalateToHuman());

        PeerReviewResult rework = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "t-1", "eng-1", "rev-1", Map.of("checks_passed", false),
                List.of("checks_passed"), 0, 2, "eng-2", false
        ));
        assertEquals("REWORK_REQUESTED", rework.decision());
        assertTrue(rework.reworkRequested());

        PeerReviewResult reassign = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "t-1", "eng-1", "rev-1", Map.of("checks_passed", false),
                List.of("checks_passed"), 2, 2, "eng-2", false
        ));
        assertEquals("REASSIGN_RECOMMENDED", reassign.decision());
        assertEquals("eng-2", reassign.recommendedReassignAgentKey());

        PeerReviewResult disagreement = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "t-1", "eng-1", "rev-1", Map.of("checks_passed", true),
                List.of("checks_passed"), 0, 2, null, true
        ));
        assertEquals("ESCALATE_DISAGREEMENT", disagreement.decision());
        assertTrue(disagreement.escalateToHuman());

        // Real AgentExecutionTaskHandler output uses criteriaSatisfied string array
        PeerReviewResult satisfiedArray = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "strategy_plan", "planner-1", "reviewer-1",
                Map.of("summary", "ok", "criteriaSatisfied", List.of("plan_steps_defined", "risks_documented")),
                List.of("plan_steps_defined", "risks_documented"), 1, 2, null, false
        ));
        assertTrue(satisfiedArray.approved());
        assertEquals("APPROVED", satisfiedArray.decision());
        assertTrue(satisfiedArray.failedCriteria().isEmpty());

        // Explicit false still fails even when listed in criteriaSatisfied
        PeerReviewResult explicitFalse = service.evaluatePeerReview(new PeerReviewRequest(
                "m-1", "strategy_plan", "planner-1", "reviewer-1",
                Map.of("risks_documented", false, "criteriaSatisfied", List.of("plan_steps_defined", "risks_documented")),
                List.of("plan_steps_defined", "risks_documented"), 2, 2, null, false
        ));
        assertFalse(explicitFalse.approved());
        assertEquals("ESCALATE_HUMAN", explicitFalse.decision());
        assertTrue(explicitFalse.escalateToHuman());
    }

    @Test
    void enforcesDelegationGuardsTenantIsolationDepthDuplicateAndPersistence() {
        when(agentRepo.findByUserIdAndAgentKey(10L, "coord-1"))
                .thenReturn(Optional.of(activeAgent(10L, "coord-1", "COORDINATOR", "[\"workflow.orchestrate\"]")));
        when(agentRepo.findByUserIdAndAgentKey(10L, "res-1"))
                .thenReturn(Optional.of(activeAgent(10L, "res-1", "RESEARCHER", "[\"knowledge.read\"]")));
        when(messageRepo.insertIfAbsent(anyLong(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyLong()))
                .thenReturn(1)
                .thenReturn(0);

        // Cross-tenant rejected
        assertThrows(UnauthorizedException.class, () -> service.delegate(10L, new DelegationRequest(
                99L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "res-1",
                DelegationMessageType.DELEGATE, List.of("knowledge.read"),
                Map.of(), Map.of(), Map.of("note", "hi"), "c1", 0, 3,
                System.currentTimeMillis() + 60_000, 0, 2
        )));

        // Self-delegation blocked
        DelegationRecord self = service.delegate(10L, new DelegationRequest(
                10L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "coord-1",
                DelegationMessageType.DELEGATE, List.of(), Map.of(), Map.of(), Map.of(), "c1",
                0, 3, System.currentTimeMillis() + 60_000, 0, 2
        ));
        assertFalse(self.accepted());

        // Depth limit enforced
        DelegationRecord tooDeep = service.delegate(10L, new DelegationRequest(
                10L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "res-1",
                DelegationMessageType.DELEGATE, List.of("knowledge.read"), Map.of(), Map.of(), Map.of(), "c1",
                3, 3, System.currentTimeMillis() + 60_000, 0, 2
        ));
        assertFalse(tooDeep.accepted());

        // Capability mismatch blocked
        DelegationRecord missingCap = service.delegate(10L, new DelegationRequest(
                10L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "res-1",
                DelegationMessageType.DELEGATE, List.of("engineering.execute"), Map.of(), Map.of(), Map.of(), "c1",
                0, 3, System.currentTimeMillis() + 60_000, 0, 2
        ));
        assertFalse(missingCap.accepted());

        // Valid delegation persisted to agent_messages
        DelegationRecord ok = service.delegate(10L, new DelegationRequest(
                10L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "res-1",
                DelegationMessageType.DELEGATE, List.of("knowledge.read"), Map.of(), Map.of(),
                Map.of("auth", "Bearer secret-token"), "c1", 0, 3,
                System.currentTimeMillis() + 60_000, 0, 2
        ));
        assertTrue(ok.accepted());
        assertTrue(ok.persistedToAgentMessages());

        // Duplicate blocked via ON CONFLICT returning 0
        DelegationRecord dup = service.delegate(10L, new DelegationRequest(
                10L, "m-1", 1L, 2L, "t1", "t2", "coord-1", "res-1",
                DelegationMessageType.DELEGATE, List.of("knowledge.read"), Map.of(), Map.of(),
                Map.of(), "c1", 0, 3, System.currentTimeMillis() + 60_000, 0, 2
        ));
        assertFalse(dup.accepted());
        assertTrue(dup.reason().contains("Duplicate"));
    }

    @Test
    void coordinatorAssessmentAndConflictResolutionEnforceGovernance() {
        MissionOrganizationPlan plan = new MissionOrganizationPlan(
                "m-1", "Ship", "STANDARD", List.of(DepartmentType.ENGINEERING, DepartmentType.QUALITY_ASSURANCE),
                List.of(),
                List.of(
                        new MissionTaskNode("t1", "Build", DepartmentType.ENGINEERING, "eng-1", List.of(), 0,
                                false, null, List.of("ok"), 2, true, "eng-2"),
                        new MissionTaskNode("t2", "Deploy", DepartmentType.ENGINEERING, "eng-1", List.of("t1"), 1,
                                true, ApprovalCategory.PRODUCTION_DEPLOYMENT, List.of("ok"), 2, true, null)
                ),
                List.of(), List.of("t2:PRODUCTION_DEPLOYMENT"), List.of("ok"), 2, 6, Map.of()
        );

        CoordinatorAssessment assessment = service.assessMission(new CoordinatorAssessmentRequest(
                "m-1", plan, Map.of("t1", "FAILED", "t2", "PENDING"),
                Map.of("eng-1", "ACTIVE"), Set.of("t2"), List.of("cnf-1")
        ));
        assertEquals("AT_RISK", assessment.overallStatus());
        assertTrue(assessment.planRevisionRecommended());
        assertFalse(assessment.authorizesSensitiveOperations());
        assertEquals(List.of("t1"), assessment.failedTasks());
        assertEquals(List.of("t2"), assessment.blockedTasks());

        ConflictResolutionDecision authConflict = service.resolveConflict(new ConflictReportRequest(
                "m-1", "t2", ConflictType.COMPLETION_DISAGREEMENT, ConflictSeverity.LOW,
                List.of("eng-1", "rev-1"), Map.of("a", 1), Map.of("b", 2), true, "auth issue", "c1"
        ));
        assertEquals("HUMAN_ESCALATION", authConflict.resolutionRoute());
        assertTrue(authConflict.requiresHumanEscalation());
        assertFalse(authConflict.resolvedByLlm());

        ConflictResolutionDecision outputConflict = service.resolveConflict(new ConflictReportRequest(
                "m-1", "t1", ConflictType.CONTRADICTORY_FINDINGS, ConflictSeverity.MEDIUM,
                List.of("res-1", "an-1"), Map.of("score", 1), Map.of("score", 2), false, "diff", "c2"
        ));
        assertEquals("INDEPENDENT_REVIEW", outputConflict.resolutionRoute());
        assertFalse(outputConflict.requiresHumanEscalation());
    }

    @Test
    void sharedMemoryGatesValidatedFindingsAndRedactsSecrets() {
        SharedContextWriteResponse unvalidated = service.writeSharedContext(10L, new SharedContextWriteRequest(
                "m-1", 100L, DepartmentType.RESEARCH, "res-1",
                MemoryKnowledgeType.VALIDATED_FINDING, "finding-1",
                Map.of("summary", "unverified"), List.of(), false, 3600L
        ));
        assertFalse(unvalidated.stored());

        SharedContextWriteResponse valid = service.writeSharedContext(10L, new SharedContextWriteRequest(
                "m-1", 100L, DepartmentType.RESEARCH, "res-1",
                MemoryKnowledgeType.VALIDATED_FINDING, "finding-1",
                Map.of("summary", "Bearer top-secret-token verified"), List.of("exec:100"), true, 3600L
        ));
        assertTrue(valid.stored());
        ArgumentCaptor<UpsertMemoryRequest> captor = ArgumentCaptor.forClass(UpsertMemoryRequest.class);
        verify(memoryService).upsertForUser(eq(10L), captor.capture());
        String serialized = captor.getValue().getValue().toString();
        assertFalse(serialized.contains("top-secret-token"));
        assertTrue(serialized.contains("[REDACTED]"));
    }

    @Test
    void adaptiveOrganizationProtectsCompletedTasksAndRoutesThroughPhase4Lifecycle() {
        MissionOrganizationPlan v1Plan = new MissionOrganizationPlan(
                "m-1", "Ship", "STANDARD", List.of(DepartmentType.ENGINEERING),
                List.of(new AgentDefinition("eng-1", AgentRoleType.ENGINEER, DepartmentType.ENGINEERING,
                        "Eng 1", "Build", List.of(), List.of("engineering.execute"), List.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), "mission:m-1", "READY")),
                List.of(new MissionTaskNode("t1", "Build", DepartmentType.ENGINEERING, "eng-1", List.of(), 0,
                        false, null, List.of("ok"), 2, true, null)),
                List.of(), List.of(), List.of("ok"), 1, 6, Map.of()
        );
        PlanVersionSnapshot v1 = new PlanVersionSnapshot(
                1, "m-1", 100L, v1Plan, "h1", "init", 10L, 1L, true, 10L, 2L, false, null
        );
        PlanVersionSnapshot v2 = new PlanVersionSnapshot(
                2, "m-1", 100L, v1Plan, "h2", "rev", 10L, 3L, false, null, null, false, 1
        );
        when(lifecycleService.listVersions(10L, "m-1")).thenReturn(List.of(v1));
        when(lifecycleService.revisePlan(eq(10L), eq("m-1"), any(RevisePlanRequest.class))).thenReturn(v2);
        when(lifecycleService.compareVersions(10L, "m-1", 1, 2)).thenReturn(new PlanDiffResult(
                1, 2, List.of(), List.of(), List.of("t1"), List.of(), List.of("t1"),
                List.of(), List.of(), List.of(), true, false, List.of("t1")
        ));

        AdaptiveOrgChangeResult blockedCompleted = service.adaptOrganization(10L, "m-1", new AdaptiveOrgChangeRequest(
                AdaptiveOrgChangeType.REASSIGN_TASK, null, null, "t1", "eng-2", null,
                Set.of("t1"), Set.of(), "reassign completed", "c1"
        ));
        assertFalse(blockedCompleted.applied());

        AdaptiveOrgChangeResult applied = service.adaptOrganization(10L, "m-1", new AdaptiveOrgChangeRequest(
                AdaptiveOrgChangeType.REASSIGN_TASK, null, null, "t1", "eng-2", null,
                Set.of(), Set.of(), "reassign pending", "c2"
        ));
        assertTrue(applied.applied());
        assertEquals(2, applied.newPlanVersion());
        assertTrue(applied.requiresReapproval());
        verify(lifecycleService).revisePlan(eq(10L), eq("m-1"), any(RevisePlanRequest.class));
    }

    @Test
    void delegationIdempotencyKeyIsFixedLengthDeterministicDistinctAndOutboxSafe() {
        var outboxWriter = mock(com.orynx.orchestrator.outbox.OutboxWriter.class);
        when(outboxWriter.isWriteEnabled()).thenReturn(true);
        var svcWithOutbox = new MissionCoordinationService(
                agentRepo, messageRepo, memoryService, lifecycleService, null, null, outboxWriter
        );

        String longMission = "mission-p10j-" + "x".repeat(60);
        String longSender = "sender-" + "a".repeat(50);
        String longRecipient = "recipient-" + "b".repeat(50);
        when(agentRepo.findByUserIdAndAgentKey(10L, longSender))
                .thenReturn(Optional.of(activeAgent(10L, longSender, "COORDINATOR", "[\"workflow.orchestrate\"]")));
        when(agentRepo.findByUserIdAndAgentKey(10L, longRecipient))
                .thenReturn(Optional.of(activeAgent(10L, longRecipient, "RESEARCHER", "[\"knowledge.read\"]")));
        when(agentRepo.findByUserIdAndAgentKey(10L, "unknown-agent")).thenReturn(Optional.empty());
        when(messageRepo.insertIfAbsent(anyLong(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyLong()))
                .thenReturn(1);

        DelegationRequest req1 = new DelegationRequest(
                10L, longMission, 17L, 15L, "intake_plan_long_key", "research_gather_long_key",
                longSender, longRecipient, DelegationMessageType.CONTEXT_HANDOFF, List.of(),
                Map.of(), Map.of(), Map.of("note", "ok"), "corr-1",
                0, 3, System.currentTimeMillis() + 60_000, 0, 2
        );
        DelegationRecord r1 = svcWithOutbox.delegate(10L, req1);
        assertTrue(r1.accepted());
        assertTrue(r1.persistedToAgentMessages());
        assertEquals(68, r1.idempotencyKey().length());
        assertTrue(("agent-msg:" + r1.idempotencyKey()).length() <= 128);

        ArgumentCaptor<String> eventIdCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxWriter).enqueue(eventIdCaptor.capture(), eq(17L), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("agent-msg:" + r1.idempotencyKey(), eventIdCaptor.getValue());
        assertEquals(78, eventIdCaptor.getValue().length());

        // Distinct logical request (attemptCount differs) produces a distinct fixed-length key
        DelegationRequest req2 = new DelegationRequest(
                10L, longMission, 17L, 15L, "intake_plan_long_key", "research_gather_long_key",
                longSender, longRecipient, DelegationMessageType.CONTEXT_HANDOFF, List.of(),
                Map.of(), Map.of(), Map.of("note", "retry"), "corr-2",
                0, 3, System.currentTimeMillis() + 60_000, 1, 2
        );
        DelegationRecord r2 = svcWithOutbox.delegate(10L, req2);
        assertTrue(r2.accepted());
        assertEquals(68, r2.idempotencyKey().length());
        assertNotEquals(r1.idempotencyKey(), r2.idempotencyKey());

        // Deterministic for identical logical request (duplicate returns same key)
        when(messageRepo.insertIfAbsent(anyLong(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyLong()))
                .thenReturn(0);
        DelegationRecord dup = svcWithOutbox.delegate(10L, req1);
        assertFalse(dup.accepted());
        assertEquals(r1.idempotencyKey(), dup.idempotencyKey());
        assertTrue(dup.reason().contains("Duplicate"));

        // Expired deadline rejected
        DelegationRecord expired = svcWithOutbox.delegate(10L, new DelegationRequest(
                10L, longMission, 17L, 15L, "intake_plan", "research_gather",
                longSender, longRecipient, DelegationMessageType.CONTEXT_HANDOFF, List.of(),
                Map.of(), Map.of(), Map.of(), "corr-exp",
                0, 3, System.currentTimeMillis() - 1_000, 0, 2
        ));
        assertFalse(expired.accepted());
        assertTrue(expired.reason().contains("deadline"));

        // Unknown recipient rejected
        assertThrows(UnauthorizedException.class, () -> svcWithOutbox.delegate(10L, new DelegationRequest(
                10L, longMission, 17L, 15L, "intake_plan", "research_gather",
                longSender, "unknown-agent", DelegationMessageType.CONTEXT_HANDOFF, List.of(),
                Map.of(), Map.of(), Map.of(), "corr-unk",
                0, 3, System.currentTimeMillis() + 60_000, 0, 2
        )));
    }
}
