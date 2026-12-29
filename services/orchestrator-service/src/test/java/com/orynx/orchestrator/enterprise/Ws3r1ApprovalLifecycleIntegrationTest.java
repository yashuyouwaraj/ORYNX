package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.agent.org.persistence.MissionEntity;
import com.orynx.orchestrator.agent.org.persistence.MissionEntityRepository;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.common.security.UserContextFilter;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.hitl.dto.HumanWaitResponse;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import com.orynx.orchestrator.secrets.SecretService;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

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
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * WS-3R.1 end-to-end orchestration test exercising:
 * InternalHttpGovernanceController (with UserContextFilter) -> HttpCallGovernanceService ->
 * EnterpriseService -> HttpActionCanonicalizer -> stateful HumanWaitRepository (with CAS) ->
 * real HumanWaitService.respondToWait / cancelWait -> WorkflowService.resumeExecution ->
 * local mock HTTP provider server.
 */
class Ws3r1ApprovalLifecycleIntegrationTest {

    private static final String SERVICE_TOKEN = "ws3r1-internal-service-token";
    private static final String ENDPOINT = "/api/v1/internal/http-governance/authorize";

    private HttpServer mockProvider;
    private int providerPort;
    private final AtomicInteger providerHits = new AtomicInteger();

    private final Map<Long, HumanWait> waitsById = new ConcurrentHashMap<>();
    private final AtomicLong waitSeq = new AtomicLong(1000L);
    private final List<EnterpriseAuditEventEntity> auditEvents = Collections.synchronizedList(new ArrayList<>());

    private Workflow workflow;
    private WorkflowExecution execution;
    private WorkflowExecutionTask execTask;
    private MissionEntity mission;
    private EnterpriseOrganizationEntity org;
    private EnterprisePolicyEntity policy;

    private HumanWaitRepository waitRepo;
    private WorkflowExecutionTaskRepository execTaskRepo;
    private WorkflowService workflowService;
    private HumanWaitService humanWaitService;
    private HttpCallGovernanceService governanceService;
    private MockMvc mockMvc;
    private Instant now;

    @BeforeEach
    void setUp() throws Exception {
        providerHits.set(0);
        waitsById.clear();
        auditEvents.clear();
        // Align fixed governance clock with real wall clock used by HumanWaitService.
        now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

        mockProvider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        providerPort = mockProvider.getAddress().getPort();
        mockProvider.createContext("/v1/orders", ex -> {
            providerHits.incrementAndGet();
            byte[] resp = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockProvider.start();

        workflow = Workflow.builder().id(50L).name("wf-http").userId(7L).status(WorkflowStatus.RUNNING).build();
        execution = WorkflowExecution.builder()
                .id(100L).workflow(workflow).userId(7L)
                .status(WorkflowStatus.RUNNING).executionGeneration(1L).build();
        execTask = WorkflowExecutionTask.builder()
                .id(200L).workflowId(50L).executionId(100L).taskKey("call-1")
                .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(1).build();
        mission = MissionEntity.builder().id(5L).missionId("m-5").userId(7L).workflowId(50L).build();

        org = EnterpriseOrganizationEntity.builder()
                .id(10L).orgKey("acme").displayName("Acme").ownerUserId(7L)
                .status(OrgStatus.ACTIVE).updatedAt(now.toEpochMilli()).build();
        policy = EnterprisePolicyEntity.builder()
                .id(1L).orgRefId(10L).version(3L)
                .httpAllowedDomainsJson("[\"127.0.0.1\"]")
                .httpBlockedDomainsJson("[]")
                .httpAllowedPortsJson("[" + providerPort + ",443]")
                .httpAllowedMethodsJson("[\"GET\",\"POST\",\"PUT\",\"PATCH\",\"DELETE\"]")
                .httpRequireApprovalMutating(true)
                .httpApprovalExemptDomainsJson("[]")
                .updatedAt(now.toEpochMilli()).build();

        EnterpriseOrganizationRepository orgRepo = mock(EnterpriseOrganizationRepository.class);
        EnterpriseWorkspaceRepository wsRepo = mock(EnterpriseWorkspaceRepository.class);
        EnterpriseMembershipRepository memberRepo = mock(EnterpriseMembershipRepository.class);
        EnterprisePolicyRepository policyRepo = mock(EnterprisePolicyRepository.class);
        EnterpriseUsageRecordRepository usageRepo = mock(EnterpriseUsageRecordRepository.class);
        EnterpriseAuditEventRepository auditRepo = mock(EnterpriseAuditEventRepository.class);
        SecretService secretService = mock(SecretService.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        execTaskRepo = mock(WorkflowExecutionTaskRepository.class);
        waitRepo = statefulWaitRepo();

        when(orgRepo.findByOrgKey("acme")).thenReturn(Optional.of(org));
        when(orgRepo.findById(10L)).thenReturn(Optional.of(org));
        EnterpriseMembershipEntity ownerMembership = EnterpriseMembershipEntity.builder()
                .orgRefId(10L).userId(7L).role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE).build();
        when(memberRepo.findByOrgRefIdAndUserId(10L, 7L)).thenReturn(Optional.of(ownerMembership));
        when(memberRepo.findByUserIdAndStatus(7L, MembershipStatus.ACTIVE)).thenReturn(List.of(ownerMembership));
        when(policyRepo.findByOrgRefId(10L)).thenReturn(Optional.of(policy));
        when(secretService.existsForUser(7L, "API_KEY")).thenReturn(true);
        when(auditRepo.save(any(EnterpriseAuditEventEntity.class))).thenAnswer(inv -> {
            EnterpriseAuditEventEntity ev = inv.getArgument(0);
            auditEvents.add(ev);
            return ev;
        });
        when(execRepo.findById(100L)).thenAnswer(inv -> Optional.of(execution));
        when(missionRepo.findFirstByWorkflowIdOrderByIdDesc(50L)).thenReturn(Optional.of(mission));
        when(execTaskRepo.findByExecutionIdAndTaskKey(100L, "call-1")).thenAnswer(inv -> Optional.of(execTask));
        when(execTaskRepo.save(any(WorkflowExecutionTask.class))).thenAnswer(inv -> inv.getArgument(0));

        workflowService = mock(WorkflowService.class);
        // Simulate real WorkflowService.resumeExecution incrementing executionGeneration (N -> N+1) and setting RUNNING
        doAnswer(inv -> {
            if (execution.getStatus() == WorkflowStatus.CANCELLED) {
                throw new IllegalStateException("Cancelled execution cannot resume");
            }
            execution.setExecutionGeneration(execution.getExecutionGeneration() + 1L);
            execution.setStatus(WorkflowStatus.RUNNING);
            workflow.setStatus(WorkflowStatus.RUNNING);
            return null;
        }).when(workflowService).resumeExecution(50L, 100L, 7L);
        doAnswer(inv -> {
            execution.setStatus(WorkflowStatus.CANCELLED);
            workflow.setStatus(WorkflowStatus.CANCELLED);
            return null;
        }).when(workflowService).cancelExecution(50L, 100L, 7L);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        humanWaitService = new HumanWaitService(waitRepo, execRepo, workflowService, txManager, null);
        ReflectionTestUtils.setField(humanWaitService, "workflowExecutionTaskRepository", execTaskRepo);

        EnterpriseService enterpriseService = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);
        governanceService = new HttpCallGovernanceService(enterpriseService, orgRepo, waitRepo, secretService);
        governanceService.setClock(Clock.fixed(now, ZoneOffset.UTC));

        InternalHttpGovernanceController controller =
                new InternalHttpGovernanceController(governanceService, execRepo, waitRepo, missionRepo);
        UserContextFilter filter = new UserContextFilter(mock(OrchestratorJwtService.class), SERVICE_TOKEN);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).addFilters(filter).build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        if (mockProvider != null) {
            mockProvider.stop(0);
        }
    }

    private HumanWaitRepository statefulWaitRepo() {
        HumanWaitRepository repo = mock(HumanWaitRepository.class);
        when(repo.insertPendingIfAbsent(anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), any(), any(), anyLong())).thenAnswer(inv -> {
            synchronized (waitsById) {
                long execId = inv.getArgument(2);
                String taskKey = inv.getArgument(3);
                boolean exists = waitsById.values().stream().anyMatch(w ->
                        w.getStatus() == HumanWaitStatus.PENDING
                                && Objects.equals(w.getExecutionId(), execId)
                                && Objects.equals(w.getTaskKey(), taskKey));
                if (exists) {
                    return 0;
                }
                long id = waitSeq.incrementAndGet();
                waitsById.put(id, HumanWait.builder()
                        .id(id)
                        .userId(inv.getArgument(0))
                        .workflowId(inv.getArgument(1))
                        .executionId(execId)
                        .taskKey(taskKey)
                        .waitType(HumanWaitType.valueOf(inv.getArgument(4)))
                        .prompt(inv.getArgument(5))
                        .expectedSignalName(inv.getArgument(6))
                        .status(HumanWaitStatus.PENDING)
                        .expiresAt(inv.getArgument(7))
                        .version(0L)
                        .createdAt(inv.getArgument(8))
                        .updatedAt(inv.getArgument(8))
                        .build());
                return 1;
            }
        });
        when(repo.findByExecutionIdAndTaskKeyAndStatus(anyLong(), anyString(), any(HumanWaitStatus.class)))
                .thenAnswer(inv -> waitsById.values().stream()
                        .filter(w -> Objects.equals(w.getExecutionId(), inv.getArgument(0))
                                && Objects.equals(w.getTaskKey(), inv.getArgument(1))
                                && w.getStatus() == inv.getArgument(2))
                        .findFirst());
        when(repo.findByIdAndUserId(anyLong(), anyLong())).thenAnswer(inv -> {
            HumanWait w = waitsById.get(inv.getArgument(0));
            return (w != null && Objects.equals(w.getUserId(), inv.getArgument(1))) ? Optional.of(w) : Optional.empty();
        });
        when(repo.findByIdAndUserIdForUpdate(anyLong(), anyLong())).thenAnswer(inv -> {
            HumanWait w = waitsById.get(inv.getArgument(0));
            return (w != null && Objects.equals(w.getUserId(), inv.getArgument(1))) ? Optional.of(w) : Optional.empty();
        });
        when(repo.existsByExecutionIdAndStatus(anyLong(), any(HumanWaitStatus.class))).thenAnswer(inv ->
                waitsById.values().stream().anyMatch(w ->
                        Objects.equals(w.getExecutionId(), inv.getArgument(0)) && w.getStatus() == inv.getArgument(1)));
        when(repo.saveAndFlush(any(HumanWait.class))).thenAnswer(inv -> {
            HumanWait w = inv.getArgument(0);
            waitsById.put(w.getId(), w);
            return w;
        });
        when(repo.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenAnswer(inv -> {
                    synchronized (waitsById) {
                        HumanWait w = waitsById.get(inv.getArgument(0));
                        Long userId = inv.getArgument(1);
                        Long expectedVersion = inv.getArgument(2);
                        String updatedJson = inv.getArgument(3);
                        Long ts = inv.getArgument(4);
                        if (w == null || !Objects.equals(w.getUserId(), userId)
                                || w.getStatus() != HumanWaitStatus.APPROVED
                                || !Objects.equals(w.getVersion(), expectedVersion)
                                || (w.getDecisionPayloadJson() != null && w.getDecisionPayloadJson().contains("\"consumedAt\""))) {
                            return 0;
                        }
                        w.setDecisionPayloadJson(updatedJson);
                        w.setVersion(w.getVersion() + 1L);
                        w.setUpdatedAt(ts);
                        return 1;
                    }
                });
        return repo;
    }

    private String authJson(String url, String method, String body, long expectedGen, Long approvalWaitId, Long missionId) {
        return """
                {
                  "orgKey": "acme",
                  "missionId": %s,
                  "workflowId": 50,
                  "executionId": 100,
                  "taskKey": "call-1",
                  "expectedGeneration": %d,
                  "approvalWaitId": %s,
                  "method": "%s",
                  "url": "%s",
                  "body": %s,
                  "secretRefs": ["API_KEY"]
                }
                """.formatted(
                missionId != null ? String.valueOf(missionId) : "null",
                expectedGen,
                approvalWaitId != null ? String.valueOf(approvalWaitId) : "null",
                method,
                url,
                body != null ? "\"" + body.replace("\"", "\\\"") + "\"" : "null"
        );
    }

    @Test
    void fullApprovalLifecycleRecoversWaitFromDbPreservesBindingAndDispatchesExactlyOnce() throws Exception {
        String url = "http://127.0.0.1:" + providerPort + "/v1/orders?a=1&b=2";
        String body = "{\"item\":\"widget\",\"token\":\"{{secret:API_KEY}}\"}";

        // 1. Initial call -> 202 APPROVAL_REQUIRED + durable PENDING wait with server-issued binding
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.approvalRequired").value(true))
                .andExpect(jsonPath("$.decision").value("APPROVAL_REQUIRED"));
        assertThat(waitsById).hasSize(1);
        assertThat(providerHits.get()).isZero();

        HumanWait pending = waitsById.values().iterator().next();
        assertThat(pending.getDecisionPayloadJson()).contains("\"approvedOperation\":\"HTTP_CALL\"");
        assertThat(pending.getDecisionPayloadJson()).contains("\"approvedActionHash\"");
        assertThat(pending.getDecisionPayloadJson()).contains("\"requestedGeneration\":1");
        String originalHash = pending.getDecisionPayloadJson();

        // 2. Duplicate initial delivery -> idempotent, still 1 pending wait
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isAccepted());
        assertThat(waitsById).hasSize(1);
        assertThat(providerHits.get()).isZero();

        // 3. Different action while approval pending -> 409 conflict
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", "{\"tampered\":true}", 1L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_PENDING_ACTION_CONFLICT"));

        // 4. Approve through REAL HumanWaitService with attacker trying to overwrite binding
        UserContext.set(7L, "owner@acme.test", "jwt");
        RespondHumanWaitRequest approveReq = new RespondHumanWaitRequest();
        approveReq.setDecision(ApprovalDecision.APPROVE);
        approveReq.setPayload(Map.of(
                "approvedActionHash", "evil-hash",
                "approvedOperation", "FAKE",
                "consumedAt", 1L,
                "note", "looks good"
        ));
        HumanWaitResponse approvedResp = humanWaitService.respondToWait(pending.getId(), approveReq);

        assertThat(approvedResp.getStatus()).isEqualTo(HumanWaitStatus.APPROVED);
        assertThat(approvedResp.getResumeDispatchStatus()).isEqualTo(ResumeDispatchStatus.DISPATCHED);
        // Critical: HTTP_CALL task MUST remain NOT COMPLETED so resumed DAG executes it!
        assertThat(execTask.getStatus()).isNotEqualTo(TaskStatus.COMPLETED);
        // Binding preserved verbatim, reserved keys stripped (preventing spoof and consumedAt DoS)
        assertThat(pending.getDecisionPayloadJson())
                .doesNotContain("evil-hash")
                .doesNotContain("\"FAKE\"")
                .doesNotContain("consumedAt")
                .contains("\"note\":\"looks good\"");
        assertThat(originalHash).contains("\"approvedPolicyVersion\":3");
        assertThat(execution.getExecutionGeneration()).isEqualTo(2L);
        verify(workflowService, times(1)).resumeExecution(50L, 100L, 7L);

        // Duplicate approval rejected
        assertThatThrownBy(() -> humanWaitService.respondToWait(pending.getId(), approveReq))
                .isInstanceOf(HumanWaitConflictException.class);

        // 5. Resumed task calls authorize with NO approvalWaitId in cfg (gen=2)
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 2L, null, 5L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true))
                .andExpect(jsonPath("$.consumedWaitId").value(pending.getId()));

        // Execute against local mock provider
        HttpResponse<String> httpRes = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url))
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(httpRes.statusCode()).isEqualTo(200);
        assertThat(providerHits.get()).isEqualTo(1);

        // 6. Duplicate resume / duplicate delivery (both null waitId and explicit waitId) -> 409 replay blocked
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 2L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_APPROVAL_ALREADY_CONSUMED"));
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 2L, pending.getId(), 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_APPROVAL_ALREADY_CONSUMED"));
        assertThat(providerHits.get()).isEqualTo(1);

        // Verify zero raw secrets/queries in enterprise audit events
        assertThat(auditEvents).isNotEmpty();
        for (var ev : auditEvents) {
            assertThat(ev.getDetailsJson()).doesNotContain("widget").doesNotContain("b=2");
        }
    }

    @Test
    void rejectsNegativeLifecycleTamperingCrossTenantMissionSpoofPolicyChangeAndConcurrentReplay() throws Exception {
        String url = "http://127.0.0.1:" + providerPort + "/v1/orders?a=1&b=2";
        String body = "{\"amount\":50}";

        // Mission spoof rejected
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 999L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.decision").value("DENY_MISSION_MISMATCH"));

        // Missing auth rejected
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isUnauthorized());

        // Create pending -> reject via real HumanWaitService -> cancels execution
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isAccepted());
        HumanWait rejWait = waitsById.values().iterator().next();
        UserContext.set(7L, "owner@acme.test", "jwt");
        RespondHumanWaitRequest rejectReq = new RespondHumanWaitRequest();
        rejectReq.setDecision(ApprovalDecision.REJECT);
        humanWaitService.respondToWait(rejWait.getId(), rejectReq);
        assertThat(execution.getStatus()).isEqualTo(WorkflowStatus.CANCELLED);

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, rejWait.getId(), 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_EXECUTION_NOT_ACTIVE"));
        assertThat(providerHits.get()).isZero();

        // Reset execution active for tampering + cross-tenant + expiry + policy + stale gen + CAS race
        execution.setStatus(WorkflowStatus.RUNNING);
        execution.setExecutionGeneration(1L);
        waitsById.clear();

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isAccepted());
        HumanWait wait = waitsById.values().iterator().next();

        // Cross-tenant user cannot approve
        UserContext.set(8L, "other@evil.test", "jwt");
        RespondHumanWaitRequest approveReq = new RespondHumanWaitRequest();
        approveReq.setDecision(ApprovalDecision.APPROVE);
        assertThatThrownBy(() -> humanWaitService.respondToWait(wait.getId(), approveReq))
                .isInstanceOf(HumanWaitNotFoundException.class);

        // Owner approves cleanly
        UserContext.set(7L, "owner@acme.test", "jwt");
        humanWaitService.respondToWait(wait.getId(), approveReq);

        // Query reorder, absent vs empty query, body change, method change all rejected
        for (String badUrl : List.of(
                "http://127.0.0.1:" + providerPort + "/v1/orders?b=2&a=1",
                "http://127.0.0.1:" + providerPort + "/v1/orders",
                "http://127.0.0.1:" + providerPort + "/v1/orders?"
        )) {
            mockMvc.perform(post(ENDPOINT)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Service-Auth", SERVICE_TOKEN)
                            .header("X-User-Id", "7")
                            .content(authJson(badUrl, "POST", body, 2L, null, 5L)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.decision").value("DENY_ACTION_HASH_MISMATCH"));
        }
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "PUT", body, 2L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_ACTION_HASH_MISMATCH"));
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", "{\"amount\":99}", 2L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_ACTION_HASH_MISMATCH"));

        // Stale generation (expected=1, DB=2)
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 1L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_STALE_GENERATION"));

        // Policy version change (3 -> 4)
        policy.setVersion(4L);
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 2L, null, 5L)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.decision").value("DENY_POLICY_VERSION_CHANGED"));
        policy.setVersion(3L);

        // Expired wait rejected
        long origExpiry = wait.getExpiresAt();
        wait.setExpiresAt(now.toEpochMilli() - 10L);
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(authJson(url, "POST", body, 2L, null, 5L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.decision").value("DENY_APPROVAL_EXPIRED"));
        wait.setExpiresAt(origExpiry);
        assertThat(providerHits.get()).isZero();

        // 16-thread concurrent authorize/CAS race -> exactly 1 winner
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                int st = mockMvc.perform(post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .header("X-Service-Auth", SERVICE_TOKEN)
                                .header("X-User-Id", "7")
                                .content(authJson(url, "POST", body, 2L, null, 5L)))
                        .andReturn().getResponse().getStatus();
                if (st == 200) winners.incrementAndGet();
                else if (st == 409) conflicts.incrementAndGet();
                return null;
            }));
        }
        ready.await(5, TimeUnit.SECONDS);
        go.countDown();
        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertThat(winners.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);
    }
}
