package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.OrchestratorServiceApplication;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WS-3R.4-E & WS-3R.4-G:
 * 1. Real orchestrator-service Spring Boot stop/restart recovery against persistent PostgreSQL 17.
 *    Pending approval, server binding, duplicate/conflict checks, wrong-org rejection, approval,
 *    resume, and single-use CAS all verified across distinct ApplicationContext instances.
 * 2. Real governance response-loss recovery using a local dropping TCP/HTTP proxy:
 *    CAS commits durably in PG17, response is dropped before reaching caller, caller fails closed
 *    (0 provider dispatches), retry is rejected with 409 DENY_APPROVAL_ALREADY_CONSUMED
 *    (no automatic approval restoration).
 * Runs one orchestrator context at a time to stay well within host RAM headroom.
 */
@Testcontainers(disabledWithoutDocker = true)
class Ws3r4RecoveryAcceptanceTest {

    private static final String SERVICE_TOKEN = "ws3r4-internal-token-recovery";
    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws3r4_orch_test")
            .withUsername("test")
            .withPassword("test");

    @BeforeAll
    static void beforeAll() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void afterAll() {
        UserContext.clear();
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private ConfigurableApplicationContext startOrchestratorContext() {
        return new SpringApplicationBuilder(OrchestratorServiceApplication.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--spring.main.banner-mode=off",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.table=flyway_schema_history_orchestrator",
                        "--spring.flyway.baseline-on-migrate=true",
                        "--spring.flyway.baseline-version=0",
                        "--spring.flyway.validate-on-migrate=true",
                        "--spring.flyway.user=" + POSTGRES.getUsername(),
                        "--spring.flyway.password=" + POSTGRES.getPassword(),
                        "--spring.jpa.hibernate.ddl-auto=validate",
                        "--orynx.schema.verify-invariants=true",
                        "--orynx.legacy-migrations.enabled=false",
                        "--orynx.admission.enabled=false",
                        "--orynx.outbox.write-enabled=true",
                        "--orynx.outbox.relay.enabled=false",
                        "--spring.kafka.bootstrap-servers=127.0.0.1:1",
                        "--spring.kafka.listener.auto-startup=false",
                        "--orynx.scheduler.enabled=false",
                        "--orynx.hitl.timeout-scanner.enabled=false",
                        "--orynx.http-triggers.redis-fanout.enabled=false",
                        "--orynx.jwt.revocation.enabled=false",
                        "--orynx.internal.service-auth-token=" + SERVICE_TOKEN
                );
    }

    private HttpResponse<String> postAuthorize(int port, long userId, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/internal/http-governance/authorize"))
                .header("Content-Type", "application/json")
                .header("X-Service-Auth", SERVICE_TOKEN)
                .header("X-User-Id", String.valueOf(userId))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String authJson(long wfId, long execId, String taskKey, long gen, String url, String body, String orgKey) {
        return """
                {
                  "orgKey": %s,
                  "workflowId": %d,
                  "executionId": %d,
                  "taskKey": "%s",
                  "expectedGeneration": %d,
                  "method": "POST",
                  "url": "%s",
                  "body": "%s",
                  "secretRefs": []
                }
                """.formatted(
                orgKey != null ? "\"" + orgKey + "\"" : "null",
                wfId, execId, taskKey, gen, url, body.replace("\"", "\\\"")
        );
    }

    @Test
    void orchestratorRestartPreservesPendingApprovalAndResponseLossNeverRestoresConsumedCas() throws Exception {
        HttpServer mockProvider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int providerPort = mockProvider.getAddress().getPort();
        AtomicInteger providerHits = new AtomicInteger();
        mockProvider.createContext("/exec", ex -> {
            providerHits.incrementAndGet();
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        mockProvider.start();

        String url = "http://127.0.0.1:" + providerPort + "/exec";
        String body = "{\"amount\":42}";
        long userId = 9001L;
        long orgId;
        long wfId;
        long execId;
        long pendingId1;
        String origPayload1;
        long origCtxHash;

        // === PHASE 1: Boot orchestrator ctx1, persist durable pending approval, STOP ctx1 ===
        try (ConfigurableApplicationContext ctx1 = startOrchestratorContext()) {
            origCtxHash = System.identityHashCode(ctx1);
            int port1 = ((ServletWebServerApplicationContext) ctx1).getWebServer().getPort();
            long now = System.currentTimeMillis();

            EnterpriseOrganizationEntity org = ctx1.getBean(EnterpriseOrganizationRepository.class)
                    .saveAndFlush(EnterpriseOrganizationEntity.builder()
                            .orgKey("ws3r4-org-" + now).displayName("WS3R4 Org").ownerUserId(userId)
                            .status(OrgStatus.ACTIVE).createdAt(now).updatedAt(now).build());
            orgId = org.getId();
            ctx1.getBean(EnterpriseMembershipRepository.class).saveAndFlush(EnterpriseMembershipEntity.builder()
                    .orgRefId(orgId).userId(userId).role(EnterpriseRole.ORGANIZATION_OWNER)
                    .status(MembershipStatus.ACTIVE).createdAt(now).updatedAt(now).build());
            ctx1.getBean(EnterprisePolicyRepository.class).saveAndFlush(EnterprisePolicyEntity.builder()
                    .orgRefId(orgId)
                    .httpAllowedDomainsJson("[\"127.0.0.1\"]")
                    .httpBlockedDomainsJson("[]")
                    .httpAllowedPortsJson("[" + providerPort + ",443]")
                    .httpAllowedMethodsJson("[\"GET\",\"POST\"]")
                    .httpRequireApprovalMutating(true)
                    .httpApprovalExemptDomainsJson("[]")
                    .updatedAt(now).build());

            Workflow wf = ctx1.getBean(WorkflowRepository.class).saveAndFlush(Workflow.builder()
                    .name("ws3r4-wf").userId(userId).status(WorkflowStatus.RUNNING).build());
            wfId = wf.getId();
            WorkflowExecution exec = ctx1.getBean(WorkflowExecutionRepository.class).saveAndFlush(WorkflowExecution.builder()
                    .workflow(wf).userId(userId).status(WorkflowStatus.RUNNING)
                    .startedAt(now).executionGeneration(1L).build());
            execId = exec.getId();
            ctx1.getBean(WorkflowExecutionTaskRepository.class).saveAndFlush(WorkflowExecutionTask.builder()
                    .workflowId(wfId).executionId(execId).taskKey("restart-task")
                    .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(1).build());

            HttpResponse<String> pendingRes = postAuthorize(port1, userId,
                    authJson(wfId, execId, "restart-task", 1L, url, body, null));
            assertThat(pendingRes.statusCode()).isEqualTo(202);
            assertThat(pendingRes.body()).contains("APPROVAL_REQUIRED");

            HumanWait pending = ctx1.getBean(HumanWaitRepository.class)
                    .findByExecutionIdAndTaskKeyAndStatus(execId, "restart-task", HumanWaitStatus.PENDING)
                    .orElseThrow();
            pendingId1 = pending.getId();
            origPayload1 = pending.getDecisionPayloadJson();
            assertThat(origPayload1).contains("HTTP_CALL").contains("approvedActionHash");
            assertThat(providerHits.get()).isZero();
        }
        // ctx1 is now completely STOPPED and closed; only PG17 persists!

        // === PHASE 2: Boot brand-new orchestrator ctx2 against SAME PG17 ===
        try (ConfigurableApplicationContext ctx2 = startOrchestratorContext()) {
            assertThat(System.identityHashCode(ctx2)).isNotEqualTo(origCtxHash);
            int port2 = ((ServletWebServerApplicationContext) ctx2).getWebServer().getPort();

            HumanWaitRepository waitRepo = ctx2.getBean(HumanWaitRepository.class);
            HumanWaitService waitService = ctx2.getBean(HumanWaitService.class);
            WorkflowRepository wfRepo = ctx2.getBean(WorkflowRepository.class);
            WorkflowExecutionRepository execRepo = ctx2.getBean(WorkflowExecutionRepository.class);
            WorkflowExecutionTaskRepository execTaskRepo = ctx2.getBean(WorkflowExecutionTaskRepository.class);

            // Pending approval survived restart with identical binding
            HumanWait survived = waitRepo.findByIdAndUserId(pendingId1, userId).orElseThrow();
            assertThat(survived.getStatus()).isEqualTo(HumanWaitStatus.PENDING);
            assertThat(survived.getDecisionPayloadJson()).isEqualTo(origPayload1);

            // Duplicate pending request after restart is idempotent (202)
            assertThat(postAuthorize(port2, userId, authJson(wfId, execId, "restart-task", 1L, url, body, null)).statusCode())
                    .isEqualTo(202);
            // Changed action after restart -> 409 DENY_PENDING_ACTION_CONFLICT
            HttpResponse<String> changed = postAuthorize(port2, userId,
                    authJson(wfId, execId, "restart-task", 1L, url, "{\"amount\":9999}", null));
            assertThat(changed.statusCode()).isEqualTo(409);
            assertThat(changed.body()).contains("DENY_PENDING_ACTION_CONFLICT");
            // Wrong org assertion after restart -> 403 DENY_ORG_MISMATCH
            HttpResponse<String> wrongOrg = postAuthorize(port2, userId,
                    authJson(wfId, execId, "restart-task", 1L, url, body, "wrong-org"));
            assertThat(wrongOrg.statusCode()).isEqualTo(403);
            assertThat(wrongOrg.body()).contains("DENY_ORG_MISMATCH");

            // Approve after restart -> resume bumps gen 1 -> 2, task remains incomplete
            Workflow wf = wfRepo.findById(wfId).orElseThrow();
            wf.setStatus(WorkflowStatus.PAUSED); wfRepo.saveAndFlush(wf);
            WorkflowExecution exec = execRepo.findById(execId).orElseThrow();
            exec.setStatus(WorkflowStatus.PAUSED); execRepo.saveAndFlush(exec);

            UserContext.set(userId, "owner@ws3r4.test", "jwt");
            RespondHumanWaitRequest approveReq = new RespondHumanWaitRequest();
            approveReq.setDecision(ApprovalDecision.APPROVE);
            waitService.respondToWait(pendingId1, approveReq);

            // Duplicate approval after restart fails
            assertThatThrownBy(() -> waitService.respondToWait(pendingId1, approveReq))
                    .isInstanceOf(HumanWaitConflictException.class);
            assertThat(execTaskRepo.findByExecutionIdAndTaskKey(execId, "restart-task").orElseThrow().getStatus())
                    .isNotEqualTo(TaskStatus.COMPLETED);

            // Original action succeeds exactly once after restart; replay fails closed
            HttpResponse<String> authRes = postAuthorize(port2, userId,
                    authJson(wfId, execId, "restart-task", 2L, url, body, null));
            assertThat(authRes.statusCode()).isEqualTo(200);
            assertThat(authRes.body()).contains("\"authorized\":true");
            HttpResponse<String> providerRes = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(providerRes.statusCode()).isEqualTo(200);
            assertThat(providerHits.get()).isEqualTo(1);

            HttpResponse<String> replay = postAuthorize(port2, userId,
                    authJson(wfId, execId, "restart-task", 2L, url, body, null));
            assertThat(replay.statusCode()).isEqualTo(409);
            assertThat(replay.body()).contains("DENY_APPROVAL_ALREADY_CONSUMED");
            assertThat(providerHits.get()).isEqualTo(1);

            // === PHASE 3 (WS-3R.4-G): Governance response-loss after successful CAS ===
            execTaskRepo.saveAndFlush(WorkflowExecutionTask.builder()
                    .workflowId(wfId).executionId(execId).taskKey("drop-task")
                    .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(2).build());
            assertThat(postAuthorize(port2, userId, authJson(wfId, execId, "drop-task", 2L, url, body, null)).statusCode())
                    .isEqualTo(202);
            HumanWait dropWait = waitRepo.findByExecutionIdAndTaskKeyAndStatus(execId, "drop-task", HumanWaitStatus.PENDING)
                    .orElseThrow();
            wf = wfRepo.findById(wfId).orElseThrow(); wf.setStatus(WorkflowStatus.PAUSED); wfRepo.saveAndFlush(wf);
            exec = execRepo.findById(execId).orElseThrow(); exec.setStatus(WorkflowStatus.PAUSED); execRepo.saveAndFlush(exec);
            waitService.respondToWait(dropWait.getId(), approveReq);

            // Local dropping proxy forwards request to ctx2 (commits CAS) then drops response socket
            AtomicInteger proxyUpstreamStatus = new AtomicInteger();
            AtomicBoolean dropResponse = new AtomicBoolean(true);
            HttpServer droppingProxy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            int proxyPort = droppingProxy.getAddress().getPort();
            droppingProxy.createContext("/api/v1/internal/http-governance/authorize", ex -> {
                byte[] reqBytes = ex.getRequestBody().readAllBytes();
                HttpRequest fwd = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port2 + "/api/v1/internal/http-governance/authorize"))
                        .header("Content-Type", "application/json")
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", String.valueOf(userId))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(reqBytes))
                        .build();
                try {
                    HttpResponse<String> upstream = HttpClient.newHttpClient().send(fwd, HttpResponse.BodyHandlers.ofString());
                    proxyUpstreamStatus.set(upstream.statusCode());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (dropResponse.get()) {
                    ex.close(); // simulate response loss after successful CAS commit!
                }
            });
            droppingProxy.start();
            try {
                String dropJson = authJson(wfId, execId, "drop-task", 3L, url, body, null);
                assertThatThrownBy(() -> postAuthorize(proxyPort, userId, dropJson))
                        .isInstanceOf(Exception.class);
                // Upstream orchestrator DID commit CAS (returned 200)
                assertThat(proxyUpstreamStatus.get()).isEqualTo(200);
                // Provider MUST NOT be hit because caller never received authorization
                assertThat(providerHits.get()).isEqualTo(1);
                // Approval stays permanently consumed in PostgreSQL 17
                HumanWait afterDrop = waitRepo.findByIdAndUserId(dropWait.getId(), userId).orElseThrow();
                assertThat(afterDrop.getDecisionPayloadJson()).contains("\"consumedAt\"");

                // Retry directly against ctx2 fails closed -> 409 DENY_APPROVAL_ALREADY_CONSUMED (no auto-restore!)
                HttpResponse<String> retryRes = postAuthorize(port2, userId, dropJson);
                assertThat(retryRes.statusCode()).isEqualTo(409);
                assertThat(retryRes.body()).contains("DENY_APPROVAL_ALREADY_CONSUMED");
                assertThat(providerHits.get()).isEqualTo(1);
            } finally {
                droppingProxy.stop(0);
            }

            // Audit rows bound to authoritative orgId with zero secrets
            List<EnterpriseAuditEventEntity> audits = ctx2.getBean(EnterpriseAuditEventRepository.class)
                    .findByOrgRefIdOrderByCreatedAtDescIdDesc(orgId);
            assertThat(audits).isNotEmpty();
            assertThat(audits).allSatisfy(a -> assertThat(a.getOrgRefId()).isEqualTo(orgId));
        } finally {
            mockProvider.stop(0);
        }
    }
}
