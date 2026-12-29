package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentMessageRepository;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.DelegationMessageType;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.DelegationRequest;
import com.orynx.orchestrator.agent.org.MissionCoordinationService;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionLifecycleService;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.*;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.workflow.*;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Phase21TenantScopedListsAndDelegationTest {

    private EnterpriseOrganizationRepository orgRepo;
    private EnterpriseMembershipRepository memberRepo;
    private EnterpriseService enterpriseService;

    private EnterpriseOrganizationEntity orgA;
    private EnterpriseOrganizationEntity orgB;
    private EnterpriseOrganizationEntity orgSusp;

    @BeforeEach
    void setUp() {
        orgRepo = mock(EnterpriseOrganizationRepository.class);
        memberRepo = mock(EnterpriseMembershipRepository.class);
        enterpriseService = new EnterpriseService(
                orgRepo,
                mock(EnterpriseWorkspaceRepository.class),
                memberRepo,
                mock(EnterprisePolicyRepository.class),
                mock(EnterpriseUsageRecordRepository.class),
                mock(EnterpriseAuditEventRepository.class)
        );

        orgA = EnterpriseOrganizationEntity.builder().id(10L).orgKey("org-a").displayName("Org A")
                .ownerUserId(7L).status(OrgStatus.ACTIVE).updatedAt(1000L).build();
        orgB = EnterpriseOrganizationEntity.builder().id(20L).orgKey("org-b").displayName("Org B")
                .ownerUserId(7L).status(OrgStatus.ACTIVE).updatedAt(2000L).build();
        orgSusp = EnterpriseOrganizationEntity.builder().id(30L).orgKey("org-susp").displayName("Suspended")
                .ownerUserId(7L).status(OrgStatus.SUSPENDED).updatedAt(3000L).build();

        when(orgRepo.findById(10L)).thenReturn(Optional.of(orgA));
        when(orgRepo.findById(20L)).thenReturn(Optional.of(orgB));
        when(orgRepo.findById(30L)).thenReturn(Optional.of(orgSusp));
        when(orgRepo.findByOrgKey("org-a")).thenReturn(Optional.of(orgA));
        when(orgRepo.findByOrgKey("org-b")).thenReturn(Optional.of(orgB));
        when(orgRepo.findByOrgKey("org-susp")).thenReturn(Optional.of(orgSusp));
    }

    private EnterpriseMembershipEntity activeMember(long orgId, long userId, EnterpriseRole role) {
        return EnterpriseMembershipEntity.builder()
                .orgRefId(orgId).userId(userId).role(role).status(MembershipStatus.ACTIVE).build();
    }

    @Test
    void resolveListScopeIsolatesMultiOrgAndProtectsLegacyNullRows() {
        // Multi-org user without orgKey -> strictly active org IDs (excludes NULL legacy)
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER),
                        activeMember(20L, 7L, EnterpriseRole.MEMBER)));
        var multiScope = enterpriseService.resolveListScope(7L, null);
        assertThat(multiScope.filterByOrgs()).isTrue();
        assertThat(multiScope.orgRefIds()).containsExactlyInAnyOrder(10L, 20L);

        // Explicit orgKey -> strictly single org
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L))
                .thenReturn(Optional.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));
        var singleScope = enterpriseService.resolveListScope(7L, "org-a");
        assertThat(singleScope.filterByOrgs()).isTrue();
        assertThat(singleScope.orgRefIds()).containsExactly(10L);

        // Single-org user without orgKey -> legacy-safe unfiltered
        when(memberRepo.findByUserIdAndStatus(2L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(activeMember(10L, 2L, EnterpriseRole.MEMBER)));
        assertThat(enterpriseService.resolveListScope(2L, null).filterByOrgs()).isFalse();

        // Suspended explicit orgKey -> rejected
        when(memberRepo.findByOrgRefIdAndUserId(30L, 7L))
                .thenReturn(Optional.of(activeMember(30L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));
        assertThatThrownBy(() -> enterpriseService.resolveListScope(7L, "org-susp"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("suspended");

        // Revoked membership -> rejected
        when(memberRepo.findByOrgRefIdAndUserId(20L, 99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> enterpriseService.resolveListScope(99L, "org-b"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("not an active member");
    }

    @Test
    void workflowListAndSummaryFilterByAuthoritativeOrgBeforePaginationAndAggregation() {
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowService wfService = new WorkflowService(
                wfRepo, mock(KafkaProducer.class), mock(WorkflowEventPublisher.class),
                mock(WorkflowTaskRepository.class), mock(WorkflowExecutionEngine.class),
                mock(ExecutionRequestProducer.class), mock(WorkflowExecutionRepository.class),
                mock(WorkflowCancellationProducer.class), mock(WorkflowPauseProducer.class),
                mock(WorkflowResumeProducer.class)
        );
        ReflectionTestUtils.setField(wfService, "enterpriseService", enterpriseService);

        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER),
                        activeMember(20L, 7L, EnterpriseRole.MEMBER)));
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L))
                .thenReturn(Optional.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));

        Workflow wfA = Workflow.builder().id(101L).userId(7L).orgRefId(10L).status(WorkflowStatus.CREATED).build();
        when(wfRepo.findByUserIdAndOrgRefIdIn(eq(7L), eq(Set.of(10L)), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(wfA)));
        when(wfRepo.findByUserIdAndOrgRefIdInAndStatus(eq(7L), eq(Set.of(10L)), eq(WorkflowStatus.CREATED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(wfA)));
        when(wfRepo.countGroupedByStatusByUserIdAndOrgRefIdIn(7L, Set.of(10L)))
                .thenReturn(List.<Object[]>of(new Object[]{WorkflowStatus.CREATED, 1L}));

        Page<Workflow> page = wfService.getAllWorkflows(PageRequest.of(0, 10), 7L, "org-a");
        assertThat(page.getContent()).extracting(Workflow::getId).containsExactly(101L);
        verify(wfRepo, never()).findByUserId(eq(7L), any());

        Page<Workflow> byStatus = wfService.getWorkflowsByStatus(WorkflowStatus.CREATED, PageRequest.of(0, 10), 7L, "org-a");
        assertThat(byStatus.getContent()).extracting(Workflow::getId).containsExactly(101L);

        var summary = wfService.getDashboardSummary(7L, "org-a");
        assertThat(summary.getTotalWorkflows()).isEqualTo(1L);
        assertThat(summary.getCreatedWorkflows()).isEqualTo(1L);
        verify(wfRepo, never()).countGroupedByStatusByUserId(7L);
    }

    @Test
    void missionListIsolatesByAuthoritativeOrgRefId() {
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        MissionLifecycleService lifecycle = new MissionLifecycleService(
                missionRepo, mock(MissionPlanVersionRepository.class),
                mock(MissionApprovalRepository.class), mock(MissionAuditEventRepository.class), null
        );
        ReflectionTestUtils.setField(lifecycle, "enterpriseService", enterpriseService);

        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER),
                        activeMember(20L, 7L, EnterpriseRole.MEMBER)));
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L))
                .thenReturn(Optional.of(activeMember(20L, 7L, EnterpriseRole.MEMBER)));

        MissionEntity mB = MissionEntity.builder().id(2L).missionId("m-b").userId(7L).orgRefId(20L)
                .state(MissionLifecycleState.PLANNED).currentPlanVersion(1).generation(1L)
                .createdAt(1000L).updatedAt(2000L).build();
        when(missionRepo.findByUserIdAndOrgRefIdInOrderByCreatedAtDescIdDesc(7L, Set.of(20L)))
                .thenReturn(List.of(mB));

        var list = lifecycle.listMissions(7L, "org-b");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).missionId()).isEqualTo("m-b");
        verify(missionRepo, never()).findByUserIdOrderByCreatedAtDescIdDesc(7L);
    }

    @Test
    void delegationRejectsCrossOrgMismatchSuspendedOrgAndOutsideScope() {
        AgentRepository agentRepo = mock(AgentRepository.class);
        AgentMessageRepository msgRepo = mock(AgentMessageRepository.class);
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);

        MissionCoordinationService coord = new MissionCoordinationService(
                agentRepo, msgRepo, mock(OrganizationalMemoryService.class),
                mock(MissionLifecycleService.class), null, null, null
        );
        ReflectionTestUtils.setField(coord, "enterpriseService", enterpriseService);
        ReflectionTestUtils.setField(coord, "workflowRepository", wfRepo);
        ReflectionTestUtils.setField(coord, "missionEntityRepository", missionRepo);

        Agent sender = Agent.builder().userId(7L).agentKey("a1").status(AgentStatus.ACTIVE).build();
        Agent recipient = Agent.builder().userId(7L).agentKey("a2").status(AgentStatus.ACTIVE).build();
        when(agentRepo.findByUserIdAndAgentKey(7L, "a1")).thenReturn(Optional.of(sender));
        when(agentRepo.findByUserIdAndAgentKey(7L, "a2")).thenReturn(Optional.of(recipient));

        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L))
                .thenReturn(Optional.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L))
                .thenReturn(Optional.of(activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)));
        when(memberRepo.findByOrgRefIdAndUserId(30L, 7L))
                .thenReturn(Optional.of(activeMember(30L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));

        // Mission in orgB, workflow in orgA -> cross-org mismatch rejected
        when(wfRepo.findById(50L)).thenReturn(Optional.of(Workflow.builder().id(50L).userId(7L).orgRefId(10L).build()));
        when(missionRepo.findByMissionId("m-mismatch")).thenReturn(Optional.of(
                MissionEntity.builder().id(1L).missionId("m-mismatch").userId(7L).orgRefId(20L).build()));

        DelegationRequest req = new DelegationRequest(
                7L, "m-mismatch", 50L, 100L, "p", "c", "a1", "a2",
                DelegationMessageType.DELEGATE, List.of(), Map.of(), Map.of(), Map.of(),
                "corr-1", 0, 3, 0L, 0, 2
        );
        assertThatThrownBy(() -> coord.delegate(7L, req))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("Cross-organization");

        // Suspended org delegation rejected
        when(wfRepo.findById(51L)).thenReturn(Optional.of(Workflow.builder().id(51L).userId(7L).orgRefId(30L).build()));
        when(missionRepo.findByMissionId("m-susp")).thenReturn(Optional.empty());
        DelegationRequest suspReq = new DelegationRequest(
                7L, "m-susp", 51L, 101L, "p", "c", "a1", "a2",
                DelegationMessageType.DELEGATE, List.of(), Map.of(), Map.of(), Map.of(),
                "corr-2", 0, 3, 0L, 0, 2
        );
        assertThatThrownBy(() -> coord.delegate(7L, suspReq))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("suspended");

        // listDelegations with wrong explicit orgKey -> rejected
        when(missionRepo.findByMissionId("m-ok")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> coord.listDelegations(7L, "m-ok", 50L, 100L, "org-b"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("outside authorized organization scope");
    }
}
