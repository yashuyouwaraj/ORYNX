package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.CoordinatorAssessment;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.SharedContextWriteResponse;
import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MissionIntelligenceServiceTest {

    private MissionLifecycleService lifecycleService;
    private MissionOrganizationService organizationService;
    private MissionCoordinationService coordinationService;
    private MissionIntelligenceService service;

    @BeforeEach
    void setUp() {
        lifecycleService = mock(MissionLifecycleService.class);
        organizationService = mock(MissionOrganizationService.class);
        coordinationService = mock(MissionCoordinationService.class);
        when(organizationService.redactSecretsForModel(anyString())).thenAnswer(inv -> {
            String s = inv.getArgument(0);
            return s.replaceAll("(?i)Bearer\\s+\\S+", "[REDACTED]");
        });
        service = new MissionIntelligenceService(lifecycleService, organizationService, coordinationService);
    }

    private MissionOrganizationPlan samplePlan() {
        return new MissionOrganizationPlan(
                "m-6", "Ship feature with Bearer secret-goal-token", "STANDARD",
                List.of(DepartmentType.ENGINEERING, DepartmentType.QUALITY_ASSURANCE),
                List.of(new AgentDefinition("eng-1", AgentRoleType.ENGINEER, DepartmentType.ENGINEERING,
                        "Eng", "Build", List.of(), List.of("engineering.execute"), List.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), "mission:m-6", "READY")),
                List.of(new MissionTaskNode("t1", "Build", DepartmentType.ENGINEERING, "eng-1",
                        List.of(), 0, true, ApprovalCategory.PRODUCTION_DEPLOYMENT,
                        List.of("checks_passed"), 2, true, "eng-2")),
                List.of(), List.of("t1:PRODUCTION_DEPLOYMENT"), List.of("All checks passed"), 1, 6, Map.of()
        );
    }

    @Test
    void buildsRedactedBoundedContextAndGeneratesEvidenceBackedRecommendations() {
        MissionOrganizationPlan plan = samplePlan();
        when(lifecycleService.getState(10L, "m-6")).thenReturn(new MissionStateResponse(
                "m-6", 100L, 10L, MissionLifecycleState.RUNNING, 1, 1, 1L,
                Set.of(MissionLifecycleState.PAUSED), "running", 1000L
        ));
        when(lifecycleService.listVersions(10L, "m-6")).thenReturn(List.of(new PlanVersionSnapshot(
                1, "m-6", 100L, plan, "hash-1", "init", 10L, 1000L, true, 10L, 1001L, false, null
        )));
        when(coordinationService.assessMission(any())).thenReturn(new CoordinatorAssessment(
                "m-6", "AT_RISK", List.of(), List.of("t1"), List.of(), Map.of("eng-1", 1),
                List.of(), true, false, 1002L
        ));

        MissionIntelligenceAssessResponse res = service.assess(10L, "m-6", new MissionIntelligenceAssessRequest(
                Map.of("t1", "FAILED"), Map.of("t1", 2), Map.of("eng-1", "UNAVAILABLE"),
                Set.of("t1"), Map.of("t0", "Bearer leak-in-output"),
                List.of("Bearer leak-in-finding"), List.of("cnf-1"),
                List.of("security.audit"), List.of("GITHUB"), true, "corr-6"
        ));

        assertFalse(res.authorizesSensitiveOperations());
        assertEquals("ASSESSMENT", res.stage());
        assertTrue(res.planRevisionRecommended());
        assertTrue(res.context().secretsRedacted());
        assertFalse(res.context().objective().contains("secret-goal-token"));
        assertFalse(res.context().upstreamOutputs().toString().contains("leak-in-output"));
        assertFalse(res.context().validatedFindings().toString().contains("leak-in-finding"));
        assertTrue(res.recommendations().stream().anyMatch(r -> r.action() == RecommendationAction.REASSIGN));
        assertTrue(res.recommendations().stream().anyMatch(r -> r.action() == RecommendationAction.REQUEST_APPROVAL));
        assertTrue(res.recommendations().stream().anyMatch(r -> r.action() == RecommendationAction.REVISE_PLAN));
        assertTrue(res.recommendations().stream().anyMatch(r -> r.action() == RecommendationAction.ESCALATE_HUMAN));
    }

    @Test
    void proposalValidatesDagProtectsCompletedTasksAndApplyChecksBaseVersion() {
        MissionOrganizationPlan plan = samplePlan();
        PlanVersionSnapshot v1 = new PlanVersionSnapshot(
                1, "m-6", 100L, plan, "hash-1", "init", 10L, 1000L, true, 10L, 1001L, false, null
        );
        when(lifecycleService.listVersions(10L, "m-6")).thenReturn(List.of(v1));
        when(lifecycleService.getState(10L, "m-6")).thenReturn(new MissionStateResponse(
                "m-6", 100L, 10L, MissionLifecycleState.AWAITING_APPROVAL, 1, null, 1L,
                Set.of(MissionLifecycleState.APPROVED), "init", 1000L
        ));
        when(lifecycleService.computeDiff(eq(1), eq(2), any(), any(), anySet(), anySet()))
                .thenReturn(new PlanDiffResult(1, 2, List.of(), List.of("t1"), List.of(), List.of(),
                        List.of(), List.of(), List.of(), List.of(), true, true, List.of("t1")));
        doThrow(new AgentValidationException("Mission plan DAG contains a cycle"))
                .when(organizationService).validatePlanDag(plan);

        ProposedAdaptivePlanResponse invalid = service.proposeAdaptivePlan(10L, "m-6", new ProposeAdaptivePlanRequest(
                "bad", null, plan, Set.of("t1"), Set.of(), false, "c1"
        ));
        assertFalse(invalid.validationPassed());
        assertEquals("PROPOSED_INVALID", invalid.stage());
        assertEquals(2, invalid.validationErrors().size());
        verify(lifecycleService, never()).revisePlan(anyLong(), anyString(), any());

        ApplyAdaptiveRevisionResponse stale = service.applyApprovedRevision(10L, "m-6", new ApplyAdaptiveRevisionRequest(
                plan, 99, "stale", Set.of(), Set.of(), "c2"
        ));
        assertFalse(stale.applied());
        assertEquals("REJECTED_STALE_BASE", stale.stage());
    }

    @Test
    void recordLearningMapsCategoriesWithProvenanceAndReviewerGate() {
        when(coordinationService.writeSharedContext(eq(10L), any())).thenReturn(
                new SharedContextWriteResponse(true, "WORKFLOW", "100", "m-m-6-learn-ok",
                        MissionCoordinationDtos.MemoryKnowledgeType.VALIDATED_FINDING, "ok")
        );
        RecordMissionLearningResponse res = service.recordLearning(10L, "m-6", new RecordMissionLearningRequest(
                100L, DepartmentType.ENGINEERING, "eng-1", LearningCategory.SUCCESS_PATTERN,
                "ok", Map.of("note", "worked"), List.of("exec:100"), true, 3600L
        ));
        assertTrue(res.stored());
        assertEquals(LearningCategory.SUCCESS_PATTERN, res.category());
    }

    @Test
    void recommendsRetryContinueAndCompleteAppropriately() {
        MissionOrganizationPlan plan = samplePlan();
        when(lifecycleService.getState(10L, "m-6")).thenReturn(new MissionStateResponse(
                "m-6", 100L, 10L, MissionLifecycleState.RUNNING, 1, 1, 1L,
                Set.of(MissionLifecycleState.PAUSED), "running", 1000L
        ));
        when(lifecycleService.listVersions(10L, "m-6")).thenReturn(List.of(new PlanVersionSnapshot(
                1, "m-6", 100L, plan, "hash-1", "init", 10L, 1000L, true, 10L, 1001L, false, null
        )));

        // RETRY within bounded limit
        when(coordinationService.assessMission(any())).thenReturn(new CoordinatorAssessment(
                "m-6", "AT_RISK", List.of(), List.of("t1"), List.of(), Map.of("eng-1", 1),
                List.of(), false, false, 1002L
        ));
        var retry = service.assess(10L, "m-6", new MissionIntelligenceAssessRequest(
                Map.of("t1", "FAILED"), Map.of("t1", 1), Map.of(), Set.of(),
                Map.of(), List.of(), List.of(), List.of(), List.of(), false, "c-r"
        ));
        assertTrue(retry.recommendations().stream().anyMatch(r -> r.action() == RecommendationAction.RETRY));

        // CONTINUE when running cleanly
        when(coordinationService.assessMission(any())).thenReturn(new CoordinatorAssessment(
                "m-6", "IN_PROGRESS", List.of(), List.of(), List.of(), Map.of("eng-1", 1),
                List.of(), false, false, 1003L
        ));
        var cont = service.assess(10L, "m-6", new MissionIntelligenceAssessRequest(
                Map.of("t1", "RUNNING"), Map.of(), Map.of(), Set.of(),
                Map.of(), List.of(), List.of(), List.of(), List.of(), false, "c-c"
        ));
        assertEquals(RecommendationAction.CONTINUE, cont.recommendations().get(0).action());

        // COMPLETE when all tasks completed
        when(coordinationService.assessMission(any())).thenReturn(new CoordinatorAssessment(
                "m-6", "COMPLETED", List.of(), List.of(), List.of("t1"), Map.of(),
                List.of(), false, false, 1004L
        ));
        var done = service.assess(10L, "m-6", new MissionIntelligenceAssessRequest(
                Map.of("t1", "COMPLETED"), Map.of(), Map.of(), Set.of(),
                Map.of(), List.of(), List.of(), List.of(), List.of(), false, "c-d"
        ));
        assertEquals(RecommendationAction.COMPLETE, done.recommendations().get(0).action());
    }
}
