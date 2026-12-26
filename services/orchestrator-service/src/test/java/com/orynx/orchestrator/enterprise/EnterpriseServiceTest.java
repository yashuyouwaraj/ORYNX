package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EnterpriseServiceTest {

    private Map<Long, EnterpriseOrganizationEntity> orgs;
    private Map<String, EnterpriseMembershipEntity> members;
    private Map<Long, EnterprisePolicyEntity> policies;
    private Map<String, EnterpriseUsageRecordEntity> usages;
    private List<EnterpriseAuditEventEntity> audits;
    private AtomicLong seq;

    private EnterpriseService service;

    @BeforeEach
    void setUp() {
        orgs = new LinkedHashMap<>();
        members = new LinkedHashMap<>();
        policies = new LinkedHashMap<>();
        usages = new LinkedHashMap<>();
        audits = new ArrayList<>();
        seq = new AtomicLong(1);

        var orgRepo = mock(EnterpriseOrganizationRepository.class);
        var wsRepo = mock(EnterpriseWorkspaceRepository.class);
        var memberRepo = mock(EnterpriseMembershipRepository.class);
        var policyRepo = mock(EnterprisePolicyRepository.class);
        var usageRepo = mock(EnterpriseUsageRecordRepository.class);
        var auditRepo = mock(EnterpriseAuditEventRepository.class);

        when(orgRepo.existsByOrgKey(anyString())).thenAnswer(i -> orgs.values().stream().anyMatch(o -> o.getOrgKey().equals(i.getArgument(0))));
        when(orgRepo.findByOrgKey(anyString())).thenAnswer(i -> orgs.values().stream().filter(o -> o.getOrgKey().equals(i.getArgument(0))).findFirst());
        when(orgRepo.save(any())).thenAnswer(i -> {
            EnterpriseOrganizationEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            orgs.put(e.getId(), e);
            return e;
        });

        when(wsRepo.findByOrgRefIdAndWorkspaceKey(anyLong(), anyString())).thenReturn(Optional.empty());
        when(wsRepo.save(any())).thenAnswer(i -> {
            EnterpriseWorkspaceEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            return e;
        });

        when(memberRepo.findByOrgRefIdAndUserId(anyLong(), anyLong())).thenAnswer(i -> Optional.ofNullable(members.get(i.getArgument(0) + ":" + i.getArgument(1))));
        when(memberRepo.findByOrgRefIdOrderByCreatedAtAsc(anyLong())).thenAnswer(i -> {
            Long orgRefId = i.getArgument(0);
            return members.values().stream().filter(m -> orgRefId.equals(m.getOrgRefId())).toList();
        });
        when(memberRepo.save(any())).thenAnswer(i -> {
            EnterpriseMembershipEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            members.put(e.getOrgRefId() + ":" + e.getUserId(), e);
            return e;
        });

        when(policyRepo.findByOrgRefId(anyLong())).thenAnswer(i -> Optional.ofNullable(policies.get(i.getArgument(0))));
        when(policyRepo.save(any())).thenAnswer(i -> {
            EnterprisePolicyEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            policies.put(e.getOrgRefId(), e);
            return e;
        });

        when(usageRepo.findByIdempotencyKey(anyString())).thenAnswer(i -> Optional.ofNullable(usages.get(i.getArgument(0))));
        when(usageRepo.findByOrgRefIdOrderByCreatedAtDesc(anyLong())).thenAnswer(i -> usages.values().stream().filter(u -> u.getOrgRefId().equals(i.getArgument(0))).toList());
        when(usageRepo.insertIfAbsent(anyString(), anyLong(), any(), anyLong(), anyString(), any(), any(), any(), any(), any(), anyBoolean(), anyLong()))
                .thenAnswer(i -> {
                    String key = i.getArgument(0);
                    if (usages.containsKey(key)) return 0;
                    EnterpriseUsageRecordEntity e = EnterpriseUsageRecordEntity.builder()
                            .id(seq.getAndIncrement())
                            .idempotencyKey(key)
                            .orgRefId(i.getArgument(1))
                            .workspaceKey(i.getArgument(2))
                            .userId(i.getArgument(3))
                            .sourceType(i.getArgument(4))
                            .provider(i.getArgument(5))
                            .modelId(i.getArgument(6))
                            .promptTokens(i.getArgument(7))
                            .completionTokens(i.getArgument(8))
                            .estimatedCostUsd(i.getArgument(9))
                            .failed(i.getArgument(10))
                            .createdAt(i.getArgument(11))
                            .build();
                    usages.put(key, e);
                    return 1;
                });
        when(usageRepo.save(any())).thenAnswer(i -> {
            EnterpriseUsageRecordEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            usages.put(e.getIdempotencyKey(), e);
            return e;
        });

        when(auditRepo.save(any())).thenAnswer(i -> {
            EnterpriseAuditEventEntity e = i.getArgument(0);
            if (e.getId() == null) e.setId(seq.getAndIncrement());
            audits.add(e);
            return e;
        });
        when(auditRepo.findByOrgRefIdOrderByCreatedAtDescIdDesc(anyLong())).thenAnswer(i -> audits.stream().filter(a -> a.getOrgRefId().equals(i.getArgument(0))).toList());

        service = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);
    }

    @Test
    void enforcesOrgIsolationRbacPrivilegeEscalationAndSeparationOfDuties() {
        OrgResponse org = service.createOrganization(1L, new CreateOrgRequest("acme", "Acme Corp", "c1"));
        assertEquals(OrgStatus.ACTIVE, org.status());

        // Non-member rejected
        assertThrows(UnauthorizedException.class, () -> service.getOrganization(99L, "acme"));

        // Owner assigns ADMIN (user 2) and VIEWER (user 3)
        service.assignMember(1L, "acme", new AssignMemberRequest(2L, EnterpriseRole.ORGANIZATION_ADMIN, MembershipStatus.ACTIVE, "c2"));
        service.assignMember(1L, "acme", new AssignMemberRequest(3L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "c3"));

        // Last-owner protection: sole active OWNER cannot be demoted or revoked
        assertThrows(com.orynx.orchestrator.agent.AgentValidationException.class, () ->
                service.assignMember(1L, "acme", new AssignMemberRequest(1L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "c2b")));
        assertThrows(com.orynx.orchestrator.agent.AgentValidationException.class, () ->
                service.assignMember(1L, "acme", new AssignMemberRequest(1L, EnterpriseRole.ORGANIZATION_OWNER, MembershipStatus.REVOKED, "c2c")));

        // ADMIN cannot escalate to OWNER
        assertThrows(UnauthorizedException.class, () ->
                service.assignMember(2L, "acme", new AssignMemberRequest(4L, EnterpriseRole.ORGANIZATION_OWNER, MembershipStatus.ACTIVE, "c4")));

        // VIEWER cannot create workspace or view audit
        assertThrows(UnauthorizedException.class, () ->
                service.createWorkspace(3L, "acme", new CreateWorkspaceRequest("ws1", "WS1", "c5")));
        assertThrows(UnauthorizedException.class, () -> service.listAuditEvents(3L, "acme"));

        // Separation of duties: creator cannot self-approve
        assertFalse(service.canApproveAction(2L, "acme", 2L));
        assertTrue(service.canApproveAction(2L, "acme", 3L));

        // Suspended org blocks mutations and model calls
        service.setOrganizationStatus(1L, "acme", OrgStatus.SUSPENDED, "c6");
        assertThrows(UnauthorizedException.class, () ->
                service.createWorkspace(1L, "acme", new CreateWorkspaceRequest("ws2", "WS2", "c7")));
        assertFalse(service.evaluateModelPolicy(1L, "acme", new ModelPolicyCheckRequest("nvidia", "m1", 1024, 0)).allowed());
    }

    @Test
    void enforcesAiModelPolicyIdempotentUsageAndAuditCompleteness() {
        service.createOrganization(1L, new CreateOrgRequest("beta", "Beta Inc", "c1"));
        service.updatePolicy(1L, "beta", new UpdatePolicyRequest(
                List.of("nvidia"), List.of("meta/llama-3.1-8b-instruct"),
                8192, 5000L, true, true, "c2"
        ));

        assertTrue(service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest("nvidia", "meta/llama-3.1-8b-instruct", 4096, 1000L)).allowed());
        assertEquals("DENY_PROVIDER", service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest("openai", "gpt-4", 1000, 0)).decision());
        assertEquals("DENY_MODEL", service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest("nvidia", "deepseek-ai/deepseek-r1", 1000, 0)).decision());
        assertEquals("DENY_CONTEXT_LIMIT", service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest("nvidia", "meta/llama-3.1-8b-instruct", 16384, 0)).decision());
        assertEquals("DENY_TOKEN_BUDGET", service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest("nvidia", "meta/llama-3.1-8b-instruct", 1000, 5000L)).decision());
        assertEquals("DENY_INVALID_REQUEST", service.evaluateModelPolicy(1L, "beta", new ModelPolicyCheckRequest(null, "meta/llama-3.1-8b-instruct", 1000, 0)).decision());
        assertTrue(service.listAuditEvents(1L, "beta").stream().anyMatch(a -> "MODEL_POLICY_DENIED".equals(a.action())));

        // Idempotent usage accounting
        assertTrue(service.recordUsage(1L, "beta", new RecordUsageRequest("u-1", "ws", "MODEL", "nvidia", "m1", 100, 50, 0.01, false)));
        assertFalse(service.recordUsage(1L, "beta", new RecordUsageRequest("u-1", "ws", "MODEL", "nvidia", "m1", 100, 50, 0.01, false)));
        assertTrue(service.recordUsage(1L, "beta", new RecordUsageRequest("u-2", "ws", "MODEL", "nvidia", "m1", null, null, null, true)));

        UsageSummaryResponse summary = service.getUsageSummary(1L, "beta");
        assertEquals(2, summary.totalRecords());
        assertEquals(1, summary.failedRecords());
        assertEquals(100, summary.totalPromptTokens());
        assertEquals(50, summary.totalCompletionTokens());
        assertTrue(summary.costIsEstimatedOnly());

        List<EnterpriseAuditResponse> trail = service.listAuditEvents(1L, "beta");
        assertTrue(trail.size() >= 2);
        assertEquals("c1", trail.get(0).correlationId());

        // Audit redacts secrets in correlationId/resourceId
        service.recordKernelAudit(1L, "beta", "KERNEL_POLICY_DENIED", "Bearer secret-res", "DENIED", "DENY_MODEL", "corr Bearer secret-corr");
        EnterpriseAuditResponse last = service.listAuditEvents(1L, "beta").get(service.listAuditEvents(1L, "beta").size() - 1);
        assertFalse(last.resourceId().contains("secret-res"));
        assertTrue(last.resourceId().contains("[REDACTED]"));
        assertFalse(last.correlationId().contains("secret-corr"));
        assertTrue(last.correlationId().contains("[REDACTED]"));
    }
}
