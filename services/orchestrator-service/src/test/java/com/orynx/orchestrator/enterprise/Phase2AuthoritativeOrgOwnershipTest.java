package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionLifecycleService;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Phase2AuthoritativeOrgOwnershipTest {

    private EnterpriseOrganizationRepository orgRepo;
    private EnterpriseWorkspaceRepository wsRepo;
    private EnterpriseMembershipRepository memberRepo;
    private EnterprisePolicyRepository policyRepo;
    private EnterpriseUsageRecordRepository usageRepo;
    private EnterpriseAuditEventRepository auditRepo;
    private EnterpriseService enterpriseService;

    private EnterpriseOrganizationEntity orgA;
    private EnterpriseOrganizationEntity orgB;
    private EnterpriseOrganizationEntity orgSuspended;

    @BeforeEach
    void setUp() {
        orgRepo = mock(EnterpriseOrganizationRepository.class);
        wsRepo = mock(EnterpriseWorkspaceRepository.class);
        memberRepo = mock(EnterpriseMembershipRepository.class);
        policyRepo = mock(EnterprisePolicyRepository.class);
        usageRepo = mock(EnterpriseUsageRecordRepository.class);
        auditRepo = mock(EnterpriseAuditEventRepository.class);
        enterpriseService = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);

        orgA = EnterpriseOrganizationEntity.builder()
                .id(10L).orgKey("org-a").displayName("Org A").ownerUserId(7L)
                .status(OrgStatus.ACTIVE).updatedAt(1000L).build();
        orgB = EnterpriseOrganizationEntity.builder()
                .id(20L).orgKey("org-b").displayName("Org B").ownerUserId(7L)
                .status(OrgStatus.ACTIVE).updatedAt(2000L).build();
        orgSuspended = EnterpriseOrganizationEntity.builder()
                .id(30L).orgKey("org-susp").displayName("Suspended Org").ownerUserId(7L)
                .status(OrgStatus.SUSPENDED).updatedAt(3000L).build();

        when(orgRepo.findById(10L)).thenReturn(Optional.of(orgA));
        when(orgRepo.findById(20L)).thenReturn(Optional.of(orgB));
        when(orgRepo.findById(30L)).thenReturn(Optional.of(orgSuspended));
        when(orgRepo.findByOrgKey("org-a")).thenReturn(Optional.of(orgA));
        when(orgRepo.findByOrgKey("org-b")).thenReturn(Optional.of(orgB));
        when(orgRepo.findByOrgKey("org-susp")).thenReturn(Optional.of(orgSuspended));
    }

    private EnterpriseMembershipEntity activeMember(long orgId, long userId, EnterpriseRole role) {
        return EnterpriseMembershipEntity.builder()
                .orgRefId(orgId).userId(userId).role(role).status(MembershipStatus.ACTIVE).build();
    }

    @Test
    void listMyOrganizationsReturnsSortedActiveMemberships() {
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(
                        activeMember(20L, 7L, EnterpriseRole.MEMBER),
                        activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER)
                ));
        List<MyOrgResponse> mine = enterpriseService.listMyOrganizations(7L);
        assertThat(mine).extracting(MyOrgResponse::orgKey).containsExactly("org-a", "org-b");
    }

    @Test
    void resolveOrgForCreateHandlesZeroSingleMultiSuspendedAndInvalidOrgs() {
        // 0 active orgs -> null (legacy non-org resource)
        when(memberRepo.findByUserIdAndStatus(1L, MembershipStatus.ACTIVE)).thenReturn(List.of());
        assertThat(enterpriseService.resolveOrgForCreate(1L, null)).isNull();

        // 1 active org -> auto-resolved
        when(memberRepo.findByUserIdAndStatus(2L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(activeMember(10L, 2L, EnterpriseRole.ORGANIZATION_OWNER)));
        assertThat(enterpriseService.resolveOrgForCreate(2L, null)).isEqualTo(10L);

        // >1 active orgs with no orgKey -> fail closed
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(
                        activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER),
                        activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)
                ));
        assertThatThrownBy(() -> enterpriseService.resolveOrgForCreate(7L, null))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("multiple active organizations");

        // >1 active orgs with explicit valid orgKey -> succeeds
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L))
                .thenReturn(Optional.of(activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)));
        assertThat(enterpriseService.resolveOrgForCreate(7L, "org-b")).isEqualTo(20L);

        // Suspended org -> rejected
        when(memberRepo.findByOrgRefIdAndUserId(30L, 7L))
                .thenReturn(Optional.of(activeMember(30L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));
        assertThatThrownBy(() -> enterpriseService.resolveOrgForCreate(7L, "org-susp"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("suspended");

        // Non-member / revoked -> rejected
        when(memberRepo.findByOrgRefIdAndUserId(10L, 99L))
                .thenReturn(Optional.of(EnterpriseMembershipEntity.builder()
                        .orgRefId(10L).userId(99L).role(EnterpriseRole.MEMBER).status(MembershipStatus.REVOKED).build()));
        assertThatThrownBy(() -> enterpriseService.resolveOrgForCreate(99L, "org-a"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("not an active member");

        // Invalid orgKey -> rejected
        when(orgRepo.findByOrgKey("no-such-org")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> enterpriseService.resolveOrgForCreate(7L, "no-such-org"))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void resolveAuthoritativeOrgForWorkflowUnblocksMultiOrgAndPreservesFailClosed() {
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE))
                .thenReturn(List.of(
                        activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER),
                        activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)
                ));
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L))
                .thenReturn(Optional.of(activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)));
        when(memberRepo.findByOrgRefIdAndUserId(30L, 7L))
                .thenReturn(Optional.of(activeMember(30L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));

        // Multi-org user with persisted workflow orgRefId -> UNBLOCKED
        EnterpriseOrganizationEntity resolved =
                enterpriseService.resolveAuthoritativeOrgForWorkflow(7L, 20L, "org-b", 20L);
        assertThat(resolved.getId()).isEqualTo(20L);
        assertThat(resolved.getOrgKey()).isEqualTo("org-b");

        // Spoofed orgKey assertion -> DENY_ORG_MISMATCH
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(7L, 20L, "org-a", null))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_ORG_MISMATCH");

        // Cross-org approval binding -> DENY_APPROVAL_ORG_MISMATCH
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(7L, 20L, null, 10L))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_APPROVAL_ORG_MISMATCH");

        // Suspended workflow org -> DENY_ORG_SUSPENDED
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(7L, 30L, null, null))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_ORG_SUSPENDED");

        // Removed/missing membership -> DENY_ORG_MEMBERSHIP_REQUIRED
        when(memberRepo.findByOrgRefIdAndUserId(20L, 88L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(88L, 20L, null, null))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_ORG_MEMBERSHIP_REQUIRED");

        // Legacy null workflowOrgRefId for multi-org user -> STILL DENY_AMBIGUOUS_ORG
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(7L, null, null, null))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_AMBIGUOUS_ORG");

        // Legacy null workflowOrgRefId for no-org user -> STILL DENY_MISSING_ORG
        when(memberRepo.findByUserIdAndStatus(55L, MembershipStatus.ACTIVE)).thenReturn(List.of());
        assertThatThrownBy(() -> enterpriseService.resolveAuthoritativeOrgForWorkflow(55L, null, null, null))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting(e -> ((HttpGovernanceException) e).getDecisionCode())
                .isEqualTo("DENY_MISSING_ORG");
    }

    @Test
    void internalGovernanceControllerRejectsMissionWorkflowOrgMismatch() {
        HttpCallGovernanceService govService = mock(HttpCallGovernanceService.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        HumanWaitRepository waitRepo = mock(HumanWaitRepository.class);
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);

        Workflow wf = Workflow.builder().id(50L).userId(7L).orgRefId(10L).status(WorkflowStatus.RUNNING).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(100L).workflow(wf).userId(7L).status(WorkflowStatus.RUNNING).executionGeneration(1L).build();
        MissionEntity mismatchedMission = MissionEntity.builder()
                .id(5L).missionId("m-5").userId(7L).workflowId(50L).orgRefId(20L).build();

        when(execRepo.findById(100L)).thenReturn(Optional.of(exec));
        when(missionRepo.findFirstByWorkflowIdOrderByIdDesc(50L)).thenReturn(Optional.of(mismatchedMission));

        InternalHttpGovernanceController controller =
                new InternalHttpGovernanceController(govService, execRepo, waitRepo, missionRepo);

        com.orynx.orchestrator.common.security.UserContext.set(7L, "u7@acme.test", "jwt");
        try {
            var res = controller.authorize(new InternalHttpGovernanceController.HttpGovernanceAuthorizeRequest(
                    "org-a", 5L, 50L, 100L, "t1", 1L, null, "POST", "https://example.com", "{}", List.of()
            ));
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(res.getBody()).containsEntry("decision", "DENY_MISSION_ORG_MISMATCH");
            verifyNoInteractions(govService);
        } finally {
            com.orynx.orchestrator.common.security.UserContext.clear();
        }
    }

    @Test
    void missionLifecycleEnforcesOrgConsistencyAndMembership() {
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        MissionPlanVersionRepository versionRepo = mock(MissionPlanVersionRepository.class);
        MissionApprovalRepository approvalRepo = mock(MissionApprovalRepository.class);
        MissionAuditEventRepository missionAuditRepo = mock(MissionAuditEventRepository.class);

        MissionLifecycleService lifecycle = new MissionLifecycleService(
                missionRepo, versionRepo, approvalRepo, missionAuditRepo, null);
        ReflectionTestUtils.setField(lifecycle, "enterpriseService", enterpriseService);

        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L))
                .thenReturn(Optional.of(activeMember(10L, 7L, EnterpriseRole.ORGANIZATION_OWNER)));
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L))
                .thenReturn(Optional.of(activeMember(20L, 7L, EnterpriseRole.ORGANIZATION_ADMIN)));

        MissionEntity existing = MissionEntity.builder()
                .id(1L).missionId("m-org").userId(7L).orgRefId(10L)
                .state(MissionLifecycleState.PLANNED).currentPlanVersion(1).generation(1L).build();
        when(missionRepo.findByMissionId("m-org")).thenReturn(Optional.of(existing));

        MissionOrganizationPlan plan = new MissionOrganizationPlan(
                "m-org", "goal", "SIMPLE", List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), 1, 1, Map.of()
        );

        // Linking a workflow from orgB (20) to mission in orgA (10) -> rejected
        assertThatThrownBy(() -> lifecycle.registerPlannedMission(7L, plan, 999L, "c1", 20L))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("organization mismatch");

        // Revoked membership blocks mission read
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> lifecycle.getState(7L, "m-org"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("not an active member");
    }
}
