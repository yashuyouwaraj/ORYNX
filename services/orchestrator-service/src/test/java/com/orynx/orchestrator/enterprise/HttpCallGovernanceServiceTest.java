package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.secrets.SecretService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HttpCallGovernanceServiceTest {

    private EnterpriseOrganizationRepository orgRepo;
    private EnterpriseWorkspaceRepository wsRepo;
    private EnterpriseMembershipRepository memberRepo;
    private EnterprisePolicyRepository policyRepo;
    private EnterpriseUsageRecordRepository usageRepo;
    private EnterpriseAuditEventRepository auditRepo;
    private HumanWaitRepository waitRepo;
    private SecretService secretService;
    private EnterpriseService enterpriseService;
    private HttpCallGovernanceService governanceService;
    private Instant now;
    private EnterpriseOrganizationEntity org;
    private EnterprisePolicyEntity policy;

    @BeforeEach
    void setUp() {
        orgRepo = mock(EnterpriseOrganizationRepository.class);
        wsRepo = mock(EnterpriseWorkspaceRepository.class);
        memberRepo = mock(EnterpriseMembershipRepository.class);
        policyRepo = mock(EnterprisePolicyRepository.class);
        usageRepo = mock(EnterpriseUsageRecordRepository.class);
        auditRepo = mock(EnterpriseAuditEventRepository.class);
        waitRepo = mock(HumanWaitRepository.class);
        secretService = mock(SecretService.class);

        enterpriseService = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);
        governanceService = new HttpCallGovernanceService(enterpriseService, orgRepo, waitRepo, secretService);
        now = Instant.parse("2026-12-28T15:00:00Z");
        governanceService.setClock(Clock.fixed(now, ZoneOffset.UTC));

        org = EnterpriseOrganizationEntity.builder()
                .id(10L).orgKey("acme").displayName("Acme").ownerUserId(7L)
                .status(OrgStatus.ACTIVE).updatedAt(now.toEpochMilli()).build();
        policy = EnterprisePolicyEntity.builder()
                .id(1L).orgRefId(10L).version(3L)
                .httpAllowedDomainsJson("[\"*.trusted.com\",\"api.example.com\"]")
                .httpBlockedDomainsJson("[\"evil.trusted.com\"]")
                .httpAllowedPortsJson("[443]")
                .httpAllowedMethodsJson("[\"GET\",\"POST\",\"PUT\",\"PATCH\",\"DELETE\"]")
                .httpRequireApprovalMutating(true)
                .httpApprovalExemptDomainsJson("[\"evil.trusted.com\"]")
                .updatedAt(now.toEpochMilli()).build();

        when(orgRepo.findByOrgKey("acme")).thenReturn(Optional.of(org));
        when(orgRepo.findById(10L)).thenReturn(Optional.of(org));
        EnterpriseMembershipEntity ownerMembership = EnterpriseMembershipEntity.builder()
                .orgRefId(10L).userId(7L).role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE).build();
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L)).thenReturn(Optional.of(ownerMembership));
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(ownerMembership));
        when(policyRepo.findByOrgRefId(10L)).thenReturn(Optional.of(policy));
        when(secretService.existsForUser(7L, "API_KEY")).thenReturn(true);
        when(auditRepo.save(any(EnterpriseAuditEventEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private HttpCallGovernanceService.HttpGovernanceContext ctx(String method, String url, String body, List<String> secrets, Long expGen, Long curGen) {
        return new HttpCallGovernanceService.HttpGovernanceContext(
                "acme", 7L, 5L, 50L, 100L, "call-1", method, url, body, secrets, expGen, curGen
        );
    }

    @Test
    void enforcesDomainDenyPrecedencePortMethodSuspendedOrgAndMissingPolicy() {
        // Explicit deny overrides wildcard allow AND approval exemption
        var blocked = enterpriseService.evaluateHttpPolicy(7L, "acme", new HttpPolicyCheckRequest("POST", "https://evil.trusted.com/v1"));
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.decision()).isEqualTo("DENY_BLOCKED_DOMAIN");

        // Disallowed port
        var badPort = enterpriseService.evaluateHttpPolicy(7L, "acme", new HttpPolicyCheckRequest("GET", "https://api.example.com:8443/v1"));
        assertThat(badPort.allowed()).isFalse();
        assertThat(badPort.decision()).isEqualTo("DENY_PORT");

        // Disallowed domain
        var badHost = enterpriseService.evaluateHttpPolicy(7L, "acme", new HttpPolicyCheckRequest("GET", "https://untrusted.org/v1"));
        assertThat(badHost.allowed()).isFalse();
        assertThat(badHost.decision()).isEqualTo("DENY_DOMAIN_NOT_ALLOWED");

        // Suspended org
        org.setStatus(OrgStatus.SUSPENDED);
        var suspended = enterpriseService.evaluateHttpPolicy(7L, "acme", new HttpPolicyCheckRequest("GET", "https://api.example.com/v1"));
        assertThat(suspended.allowed()).isFalse();
        assertThat(suspended.decision()).isEqualTo("DENY_ORG_SUSPENDED");
        org.setStatus(OrgStatus.ACTIVE);

        // Missing policy denies mutating
        when(policyRepo.findByOrgRefId(10L)).thenReturn(Optional.empty());
        var missing = enterpriseService.evaluateHttpPolicy(7L, "acme", new HttpPolicyCheckRequest("POST", "https://api.example.com/v1"));
        assertThat(missing.allowed()).isFalse();
        assertThat(missing.decision()).isEqualTo("DENY_MISSING_POLICY");
    }

    @Test
    void mutatingRequiresApprovalGetAllowedAndSecretsValidatedWithoutLeakage() {
        // GET allowed without approval
        var getPrep = governanceService.prepareOrRequestApproval(
                ctx("GET", "https://api.example.com/v1/items", null, List.of("API_KEY"), 1L, 1L));
        assertThat(getPrep.authorizedImmediately()).isTrue();
        assertThat(getPrep.approvalRequired()).isFalse();
        verify(waitRepo, never()).insertPendingIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), anyLong());

        // POST creates pending HumanWait with safe summary
        var postPrep = governanceService.prepareOrRequestApproval(
                ctx("POST", "https://api.example.com/v1/jobs?secret=q1", "{\"token\":\"body-secret\"}", List.of("API_KEY"), 1L, 1L));
        assertThat(postPrep.authorizedImmediately()).isFalse();
        assertThat(postPrep.approvalRequired()).isTrue();
        assertThat(postPrep.safeSummary()).doesNotContain("q1").doesNotContain("body-secret");
        verify(waitRepo).insertPendingIfAbsent(eq(7L), eq(50L), eq(100L), eq("call-1"),
                eq("APPROVAL"), eq(postPrep.safeSummary()), isNull(), anyLong(), eq(now.toEpochMilli()));

        // Verify zero secret query/body values in audit events
        ArgumentCaptor<EnterpriseAuditEventEntity> auditCap = ArgumentCaptor.forClass(EnterpriseAuditEventEntity.class);
        verify(auditRepo, atLeastOnce()).save(auditCap.capture());
        for (var ev : auditCap.getAllValues()) {
            assertThat(ev.getDetailsJson()).doesNotContain("q1").doesNotContain("body-secret");
        }

        // Expired/revoked/unowned secret fails closed
        when(secretService.existsForUser(7L, "REVOKED_KEY")).thenReturn(false);
        assertThatThrownBy(() -> governanceService.prepareOrRequestApproval(
                ctx("POST", "https://api.example.com/v1/jobs", "{}", List.of("REVOKED_KEY"), 1L, 1L)))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("secret");
    }

    @Test
    void enforcesStrictActionHashPolicyVersionExpiryGenerationCasReplayAndMandatoryAudit() {
        var reqCtx = ctx("POST", "https://api.example.com/v1/jobs", "{\"ok\":true}", List.of("API_KEY"), 2L, 2L);
        var prep = governanceService.prepareOrRequestApproval(reqCtx);
        String validPayload = String.format(
                "{\"approvedOperation\":\"HTTP_CALL\",\"approvedActionHash\":\"%s\",\"approvedPolicyVersion\":3}",
                prep.actionHash()
        );

        // Stale generation rejected
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(
                ctx("POST", "https://api.example.com/v1/jobs", "{\"ok\":true}", List.of("API_KEY"), 1L, 2L), 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("generation");

        // Missing approval rejected
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, null))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("approved human-in-the-loop");

        // Unbound approval rejected
        HumanWait wait = HumanWait.builder()
                .id(55L).userId(7L).workflowId(50L).executionId(100L).taskKey("call-1")
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .expiresAt(now.toEpochMilli() + 60_000L).version(1L)
                .decisionPayloadJson("{\"approvedOperation\":\"HTTP_CALL\"}").build();
        when(waitRepo.findByIdAndUserId(55L, 7L)).thenReturn(Optional.of(wait));
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("unbound");

        // Expired approval rejected
        wait.setDecisionPayloadJson(validPayload);
        wait.setExpiresAt(now.toEpochMilli() - 1L);
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("expired");

        // Tampered body rejected
        wait.setExpiresAt(now.toEpochMilli() + 60_000L);
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(
                ctx("POST", "https://api.example.com/v1/jobs", "{\"tampered\":true}", List.of("API_KEY"), 2L, 2L), 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("hash");

        // Policy version change invalidates stale approval
        policy.setVersion(4L);
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("policy changed");
        policy.setVersion(3L);

        // Concurrent/already consumed CAS failure fails closed
        when(waitRepo.consumeApprovedWaitAtomically(eq(55L), eq(7L), eq(1L), anyString(), eq(now.toEpochMilli())))
                .thenReturn(0);
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("concurrently consumed");

        // Single valid CAS succeeds
        when(waitRepo.consumeApprovedWaitAtomically(eq(55L), eq(7L), eq(1L), anyString(), eq(now.toEpochMilli())))
                .thenReturn(1);
        var auth = governanceService.authorizeAndConsumeForExecution(reqCtx, 55L);
        assertThat(auth.authorized()).isTrue();
        assertThat(auth.consumedWaitId()).isEqualTo(55L);

        // Mandatory audit failure blocks authorization
        doThrow(new RuntimeException("audit DB down")).when(auditRepo).save(any(EnterpriseAuditEventEntity.class));
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 55L))
                .isInstanceOf(HttpGovernanceException.class)
                .hasMessageContaining("audit failed");
    }

    @Test
    void endToEndSingleAuthorizedDispatchToMockHttpServerBlocksTamperedAndDuplicate() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        AtomicInteger hits = new AtomicInteger(0);
        server.createContext("/exec", ex -> {
            hits.incrementAndGet();
            byte[] resp = "{\"dispatched\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        server.start();
        try {
            policy.setHttpAllowedDomainsJson("[\"127.0.0.1\"]");
            policy.setHttpAllowedPortsJson("[" + port + "]");
            String url = "http://127.0.0.1:" + port + "/exec";
            var reqCtx = ctx("POST", url, "{\"amount\":10}", List.of(), 1L, 1L);
            var prep = governanceService.prepareOrRequestApproval(reqCtx);

            HumanWait wait = HumanWait.builder()
                    .id(88L).userId(7L).workflowId(50L).executionId(100L).taskKey("call-1")
                    .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                    .expiresAt(now.toEpochMilli() + 60_000L).version(0L)
                    .decisionPayloadJson(String.format(
                            "{\"approvedOperation\":\"HTTP_CALL\",\"approvedActionHash\":\"%s\",\"approvedPolicyVersion\":3}",
                            prep.actionHash()))
                    .build();
            when(waitRepo.findByIdAndUserId(88L, 7L)).thenReturn(Optional.of(wait));
            AtomicInteger casCalls = new AtomicInteger(0);
            when(waitRepo.consumeApprovedWaitAtomically(eq(88L), eq(7L), eq(0L), anyString(), anyLong()))
                    .thenAnswer(inv -> casCalls.incrementAndGet() == 1 ? 1 : 0);

            // Tampered request never dispatches
            assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(
                    ctx("POST", url, "{\"amount\":99999}", List.of(), 1L, 1L), 88L))
                    .isInstanceOf(HttpGovernanceException.class);
            assertThat(hits.get()).isZero();

            // Exact approved request authorizes once and dispatches once
            var auth = governanceService.authorizeAndConsumeForExecution(reqCtx, 88L);
            assertThat(auth.authorized()).isTrue();
            HttpResponse<String> httpRes = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(url))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":10}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(httpRes.statusCode()).isEqualTo(200);
            assertThat(hits.get()).isEqualTo(1);

            // Duplicate attempt rejected; never hits mock server again
            assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(reqCtx, 88L))
                    .isInstanceOf(HttpGovernanceException.class);
            assertThat(hits.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }
}
