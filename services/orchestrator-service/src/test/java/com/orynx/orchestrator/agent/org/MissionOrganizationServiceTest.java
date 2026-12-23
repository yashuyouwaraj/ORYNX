package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.memory.MemoryScope;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MissionOrganizationServiceTest {

    @Mock
    private AgentService agentService;
    @Mock
    private AgentRepository agentRepository;
    @Mock
    private OrganizationalMemoryService memoryService;
    @Mock
    private WorkflowRepository workflowRepository;

    private MissionOrganizationService service() {
        return new MissionOrganizationService(agentService, agentRepository, memoryService, workflowRepository);
    }

    @Test
    void simpleMissionCreatesMinimalOrganizationWithoutUnnecessaryDepartments() {
        MissionOrganizationPlan plan = service().planOrganization(new PlanMissionRequest(
                "simple-1", "Format this text note", List.of(), false, 2
        ));

        assertEquals("SIMPLE", plan.complexity());
        assertEquals(3, plan.agents().size());
        assertEquals(List.of(DepartmentType.OPERATIONS, DepartmentType.QUALITY_ASSURANCE), plan.departments());
        assertTrue(plan.approvalCheckpoints().isEmpty());
        assertTrue(plan.agents().stream().allMatch(a -> Boolean.FALSE.equals(a.executionConstraints().get("canSelfApprove"))));
    }

    @Test
    void complexMissionDynamicallyCreatesAllRequiredDepartmentsAgentsAndParallelWaves() {
        MissionOrganizationPlan plan = service().planOrganization(new PlanMissionRequest(
                "complex-1",
                "Research market data in Excel, design strategy, implement GitHub PR, notify Slack and email customer, and deploy to production with security audit",
                List.of("GITHUB", "GMAIL", "SLACK", "MICROSOFT_ONEDRIVE"),
                true,
                3
        ));

        assertEquals("COMPLEX", plan.complexity());
        assertEquals(8, plan.departments().size());
        assertEquals(8, plan.agents().size());
        assertTrue(plan.parallelWaves() >= 4);

        // Parallel branches share the same wave
        long wave1Count = plan.tasks().stream().filter(t -> t.wave() == 1).count();
        assertEquals(2, wave1Count, "Research and Data Analysis should run in parallel in wave 1");

        // Sensitive actions require HITL approval
        assertFalse(plan.approvalCheckpoints().isEmpty());
        assertTrue(plan.approvalCheckpoints().stream().anyMatch(c -> c.contains("EXTERNAL_COMMUNICATION")));
        assertTrue(plan.approvalCheckpoints().stream().anyMatch(c -> c.contains("PRODUCTION_DEPLOYMENT")));
        assertTrue(plan.approvalCheckpoints().stream().anyMatch(c -> c.contains("MICROSOFT_FILE_MUTATION")));
    }

    @Test
    void communicationGuardPreventsSelfLoopsDuplicatesAndExceedingMaxHops() {
        MissionOrganizationService svc = service();

        CommunicationGuardResult selfLoop = svc.evaluateCommunicationHop(Set.of(), "a", "a", "t1", 0, 6);
        assertFalse(selfLoop.allowed());

        CommunicationGuardResult duplicate = svc.evaluateCommunicationHop(Set.of("a->b:t1"), "a", "b", "t1", 1, 6);
        assertFalse(duplicate.allowed());

        CommunicationGuardResult maxHop = svc.evaluateCommunicationHop(Set.of(), "a", "b", "t2", 6, 6);
        assertFalse(maxHop.allowed());

        CommunicationGuardResult allowed = svc.evaluateCommunicationHop(Set.of(), "a", "b", "t2", 2, 6);
        assertTrue(allowed.allowed());
        assertEquals(3, allowed.hopCount());
    }

    @Test
    void qualityGateBlocksSelfClaimedSuccessRetriesThenEscalatesToHuman() {
        MissionOrganizationService svc = service();

        ValidateAgentOutputResponse retry = svc.validateAgentOutput(new ValidateAgentOutputRequest(
                "m1", "task_a", "agent_a", true,
                Map.of("summary", "ok"),
                List.of("summary", "sources_cited"),
                1, 2, "agent_fallback"
        ));
        assertFalse(retry.approved());
        assertEquals("RETRY", retry.decision());
        assertTrue(retry.shouldRetry());
        assertFalse(retry.escalateToHuman());
        assertEquals(List.of("sources_cited"), retry.failedCriteria());

        ValidateAgentOutputResponse escalate = svc.validateAgentOutput(new ValidateAgentOutputRequest(
                "m1", "task_a", "agent_a", true,
                Map.of(),
                List.of("sources_cited"),
                2, 2, "agent_fallback"
        ));
        assertFalse(escalate.approved());
        assertEquals("ESCALATE_HUMAN", escalate.decision());
        assertTrue(escalate.escalateToHuman());
        assertEquals("agent_fallback", escalate.recommendedReassignAgentKey());

        ValidateAgentOutputResponse approved = svc.validateAgentOutput(new ValidateAgentOutputRequest(
                "m1", "task_a", "agent_a", true,
                Map.of("sources_cited", true),
                List.of("sources_cited"),
                1, 2, null
        ));
        assertTrue(approved.approved());
        assertEquals("APPROVED", approved.decision());
    }

    @Test
    void governanceEnforcesHumanApprovalAndExactActionHashBinding() {
        MissionOrganizationService svc = service();

        assertTrue(svc.validateGovernanceApproval("agent-1", null, false, false));
        assertFalse(svc.validateGovernanceApproval("agent-1", ApprovalCategory.EXTERNAL_COMMUNICATION, false, true));
        assertFalse(svc.validateGovernanceApproval("agent-1", ApprovalCategory.GITHUB_MUTATION, true, false));
        assertTrue(svc.validateGovernanceApproval("agent-1", ApprovalCategory.MICROSOFT_FILE_MUTATION, true, true));
    }

    @Test
    void missionCompletionEvaluatesIncompletePendingApprovalsFailuresAndSuccess() {
        MissionOrganizationService svc = service();
        List<MissionTaskNode> tasks = List.of(
                new MissionTaskNode("t1", "Exec", DepartmentType.OPERATIONS, "a1", List.of(), 0, true,
                        ApprovalCategory.EXTERNAL_COMMUNICATION, List.of(), 2, true, null),
                new MissionTaskNode("t2", "Review", DepartmentType.QUALITY_ASSURANCE, "a2", List.of("t1"), 1, false,
                        null, List.of(), 2, true, null)
        );

        assertEquals("FAILED", svc.evaluateMissionCompletion(tasks, Map.of("t1", "FAILED"), Set.of()).status());
        assertEquals("AWAITING_APPROVAL", svc.evaluateMissionCompletion(tasks, Map.of("t1", "COMPLETED", "t2", "COMPLETED"), Set.of()).status());
        assertEquals("IN_PROGRESS", svc.evaluateMissionCompletion(tasks, Map.of("t1", "COMPLETED"), Set.of("t1")).status());

        MissionCompletionResult done = svc.evaluateMissionCompletion(tasks, Map.of("t1", "COMPLETED", "t2", "COMPLETED"), Set.of("t1"));
        assertTrue(done.complete());
        assertEquals("COMPLETED", done.status());
    }

    @Test
    void provisionEnforcesWorkflowOwnershipIsIdempotentAndWritesScopedMemory() {
        MissionOrganizationService svc = service();
        MissionOrganizationPlan plan = svc.planOrganization(new PlanMissionRequest(
                "iso-1", "Send Slack summary", List.of("SLACK"), false, 2
        ));

        when(workflowRepository.findByIdAndUserId(99L, 10L)).thenReturn(Optional.empty());
        assertThrows(WorkflowNotFoundException.class, () ->
                svc.provisionOrganization(10L, new ProvisionMissionOrgRequest(plan, 99L)));

        // Re-provision without workflow: first agent exists, others created
        String firstKey = plan.agents().get(0).agentKey();
        when(agentRepository.existsByUserIdAndAgentKey(eq(10L), eq(firstKey))).thenReturn(true);
        when(agentRepository.existsByUserIdAndAgentKey(eq(10L), argThat(k -> !firstKey.equals(k)))).thenReturn(false);

        ProvisionMissionOrgResponse res = svc.provisionOrganization(10L, new ProvisionMissionOrgRequest(plan, null));
        assertEquals(List.of(firstKey), res.reusedAgentKeys());
        assertEquals(plan.agents().size() - 1, res.createdAgentKeys().size());
        assertEquals("org-missions", res.memoryScopeKey());

        ArgumentCaptor<UpsertMemoryRequest> memCaptor = ArgumentCaptor.forClass(UpsertMemoryRequest.class);
        verify(memoryService).upsertForUser(eq(10L), memCaptor.capture());
        assertEquals(MemoryScope.ORG, memCaptor.getValue().getScope());
        assertEquals("mission-org-iso-1", memCaptor.getValue().getMemoryKey());
    }
}
