package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.secrets.SecretService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * WS-3R.2-B: Authoritative organization identity and isolation tests.
 * Proves cfg.orgKey is treated solely as an assertion, never as authority.
 */
class Ws3r2OrgIdentityIsolationTest {

    private EnterpriseOrganizationRepository orgRepo;
    private EnterpriseMembershipRepository memberRepo;
    private EnterprisePolicyRepository policyRepo;
    private EnterpriseAuditEventRepository auditRepo;
    private HumanWaitRepository waitRepo;
    private EnterpriseService enterpriseService;
    private HttpCallGovernanceService governanceService;
    private Instant now;

    private EnterpriseOrganizationEntity orgA;
    private EnterpriseOrganizationEntity orgB;
    private EnterpriseMembershipEntity memA;
    private EnterpriseMembershipEntity memB;
    private EnterprisePolicyEntity policyA;

    @BeforeEach
    void setUp() {
        orgRepo = mock(EnterpriseOrganizationRepository.class);
        EnterpriseWorkspaceRepository wsRepo = mock(EnterpriseWorkspaceRepository.class);
        memberRepo = mock(EnterpriseMembershipRepository.class);
        policyRepo = mock(EnterprisePolicyRepository.class);
        EnterpriseUsageRecordRepository usageRepo = mock(EnterpriseUsageRecordRepository.class);
        auditRepo = mock(EnterpriseAuditEventRepository.class);
        waitRepo = mock(HumanWaitRepository.class);
        SecretService secretService = mock(SecretService.class);

        enterpriseService = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);
        governanceService = new HttpCallGovernanceService(enterpriseService, orgRepo, waitRepo, secretService);
        now = Instant.parse("2026-12-28T16:30:00Z");
        governanceService.setClock(Clock.fixed(now, ZoneOffset.UTC));

        orgA = EnterpriseOrganizationEntity.builder()
                .id(10L).orgKey("org-a").displayName("Org A").ownerUserId(7L)
                .status(OrgStatus.ACTIVE).updatedAt(now.toEpochMilli()).build();
        orgB = EnterpriseOrganizationEntity.builder()
                .id(20L).orgKey("org-b").displayName("Org B").ownerUserId(8L)
                .status(OrgStatus.ACTIVE).updatedAt(now.toEpochMilli()).build();
        memA = EnterpriseMembershipEntity.builder()
                .orgRefId(10L).userId(7L).role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE).build();
        memB = EnterpriseMembershipEntity.builder()
                .orgRefId(20L).userId(7L).role(EnterpriseRole.MEMBER)
                .status(MembershipStatus.ACTIVE).build();
        policyA = EnterprisePolicyEntity.builder()
                .id(1L).orgRefId(10L).version(3L)
                .httpAllowedDomainsJson("[\"api.trusted.com\"]")
                .httpBlockedDomainsJson("[]")
                .httpAllowedPortsJson("[443]")
                .httpAllowedMethodsJson("[\"GET\",\"POST\"]")
                .httpRequireApprovalMutating(true)
                .httpApprovalExemptDomainsJson("[]")
                .updatedAt(now.toEpochMilli()).build();

        when(orgRepo.findById(10L)).thenReturn(Optional.of(orgA));
        when(orgRepo.findById(20L)).thenReturn(Optional.of(orgB));
        when(orgRepo.findByOrgKey("org-a")).thenReturn(Optional.of(orgA));
        when(orgRepo.findByOrgKey("org-b")).thenReturn(Optional.of(orgB));
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L)).thenReturn(Optional.of(memA));
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(memA));
        when(policyRepo.findByOrgRefId(10L)).thenReturn(Optional.of(policyA));
        when(secretService.existsForUser(7L, "API_KEY")).thenReturn(true);
        when(auditRepo.save(any(EnterpriseAuditEventEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private HttpCallGovernanceService.HttpGovernanceContext ctx(String orgKey, Long userId, Long gen) {
        return new HttpCallGovernanceService.HttpGovernanceContext(
                orgKey, userId, 5L, 50L, 100L, "call-1",
                "POST", "https://api.trusted.com/v1/items", "{\"k\":1}",
                List.of("API_KEY"), gen, gen
        );
    }

    @Test
    void derivesAuthoritativeOrgWithoutCfgOrgKeyAndWritesAuthoritativeAuditOrgId() {
        var prep = governanceService.prepareOrRequestApproval(ctx(null, 7L, 1L));
        assertThat(prep.approvalRequired()).isTrue();

        ArgumentCaptor<EnterpriseAuditEventEntity> cap = ArgumentCaptor.forClass(EnterpriseAuditEventEntity.class);
        verify(auditRepo, atLeastOnce()).save(cap.capture());
        assertThat(cap.getAllValues()).allSatisfy(ev -> assertThat(ev.getOrgRefId()).isEqualTo(10L));
    }

    @Test
    void rejectsMismatchedMissingAmbiguousInactiveAndSuspendedOrgWithoutCreatingWait() {
        // 1. Mismatched cfg.orgKey assertion
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(ctx("org-b", 7L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_ORG_MISMATCH");

        // 2. Missing org membership
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of());
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(ctx("org-a", 7L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_MISSING_ORG");

        // 3. Ambiguous multi-org membership (cfg.orgKey MUST NOT break the tie)
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(memA, memB));
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(ctx("org-a", 7L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_AMBIGUOUS_ORG");

        // 4. Suspended org
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(memA));
        orgA.setStatus(OrgStatus.SUSPENDED);
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(ctx("org-a", 7L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_ORG_SUSPENDED");
        orgA.setStatus(OrgStatus.ACTIVE);

        // 5. No pending HumanWait created for ANY unauthorized org attempt
        verify(waitRepo, never()).insertPendingIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void rejectsOrgChangedBetweenPendingApprovalAndResumeOrCasConsumption() {
        var reqCtx = ctx(null, 7L, 1L);
        var prep = governanceService.prepareOrRequestApproval(reqCtx);

        // User's active org changes from org-a (10) -> org-b (20) after pending wait created
        EnterpriseMembershipEntity switched = EnterpriseMembershipEntity.builder()
                .orgRefId(20L).userId(7L).role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE).build();
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(switched));
        when(memberRepo.findByOrgRefIdAndUserId(20L, 7L)).thenReturn(Optional.of(switched));

        // Pending wait check rejects org drift
        HumanWait pending = HumanWait.builder()
                .id(50L).userId(7L).workflowId(50L).executionId(100L).taskKey("call-1")
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.PENDING)
                .decisionPayloadJson("{\"approvedOperation\":\"HTTP_CALL\",\"approvedOrgId\":10,\"approvedActionHash\":\""
                        + prep.actionHash() + "\",\"approvedPolicyVersion\":3,\"requestedGeneration\":1}")
                .build();
        when(waitRepo.findByExecutionIdAndTaskKeyAndStatus(100L, "call-1", HumanWaitStatus.PENDING))
                .thenReturn(Optional.of(pending));
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(ctx(null, 7L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_APPROVAL_ORG_MISMATCH");

        // Approved wait CAS check rejects org mismatch (never consumes across orgs)
        HumanWait approved = HumanWait.builder()
                .id(51L).userId(7L).workflowId(50L).executionId(100L).taskKey("call-1")
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .expiresAt(now.toEpochMilli() + 60_000L).version(0L)
                .decisionPayloadJson("{\"approvedOperation\":\"HTTP_CALL\",\"approvedOrgId\":10,\"approvedActionHash\":\""
                        + prep.actionHash() + "\",\"approvedPolicyVersion\":3,\"requestedGeneration\":1}")
                .build();
        when(waitRepo.findByIdAndUserId(51L, 7L)).thenReturn(Optional.of(approved));
        when(policyRepo.findByOrgRefId(20L)).thenReturn(Optional.of(EnterprisePolicyEntity.builder()
                .id(2L).orgRefId(20L).version(3L)
                .httpAllowedDomainsJson("[\"api.trusted.com\"]").httpBlockedDomainsJson("[]")
                .httpAllowedPortsJson("[443]").httpAllowedMethodsJson("[\"POST\"]")
                .httpRequireApprovalMutating(true).httpApprovalExemptDomainsJson("[]")
                .updatedAt(now.toEpochMilli()).build()));
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(ctx(null, 7L, 2L), 51L))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_APPROVAL_ORG_MISMATCH");
        verify(waitRepo, never()).consumeApprovedWaitAtomically(any(), any(), any(), any(), anyLong());

        // Cross-org user (userId=8 belonging to orgB) cannot consume user 7's approval
        when(memberRepo.findByUserIdAndStatus(8L, MembershipStatus.ACTIVE)).thenReturn(List.of(
                EnterpriseMembershipEntity.builder().orgRefId(20L).userId(8L)
                        .role(EnterpriseRole.ORGANIZATION_OWNER).status(MembershipStatus.ACTIVE).build()));
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(ctx("org-a", 8L, 2L), 51L))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_ORG_MISMATCH");
    }
}
