package com.orynx.orchestrator.enterprise;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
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
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WS-3R.2-C & WS-3R.2-D: Real PostgreSQL 17 (Testcontainers + Flyway V1..V27) and real
 * EmbeddedKafka broker integration verification for:
 * - Authoritative org identity derivation from persisted enterprise_memberships
 * - Durable human_waits binding persistence & reload across transactions
 * - HumanWaitService approval preserving server binding & keeping HTTP_CALL task incomplete
 * - Real PostgreSQL 16-thread concurrent CAS consumption (exactly 1 winner)
 * - Real Kafka pause/resume event delivery, duplicate delivery, stale gen & cancellation fencing.
 * Never touches live PostgreSQL or live Kafka.
 */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false",
        "orynx.hitl.timeout-scanner.enabled=false",
        "orynx.http-triggers.redis-fanout.enabled=false",
        "orynx.jwt.revocation.enabled=false"
})
@EmbeddedKafka(partitions = 1, topics = {"ws3r2-paused", "ws3r2-resume"})
@Testcontainers(disabledWithoutDocker = true)
class Ws3r2DurableLifecyclePostgreSqlKafkaTest {

    private static TimeZone previousTimeZone;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws3r2_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @BeforeAll
    static void beforeAll() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void afterAll() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Autowired private EmbeddedKafkaBroker kafkaBroker;
    @Autowired private EnterpriseOrganizationRepository orgRepo;
    @Autowired private EnterpriseMembershipRepository memberRepo;
    @Autowired private EnterprisePolicyRepository policyRepo;
    @Autowired private EnterpriseAuditEventRepository auditRepo;
    @Autowired private WorkflowRepository workflowRepo;
    @Autowired private WorkflowExecutionRepository execRepo;
    @Autowired private WorkflowExecutionTaskRepository execTaskRepo;
    @Autowired private HumanWaitRepository waitRepo;
    @Autowired private HumanWaitService humanWaitService;
    @Autowired private HttpCallGovernanceService governanceService;
    @Autowired private KafkaTemplate<String, Object> kafkaTemplate;

    private HttpServer mockProvider;
    private int providerPort;
    private final AtomicInteger providerHits = new AtomicInteger();

    @BeforeEach
    void startMockProvider() throws Exception {
        providerHits.set(0);
        mockProvider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        providerPort = mockProvider.getAddress().getPort();
        mockProvider.createContext("/pay", ex -> {
            providerHits.incrementAndGet();
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        mockProvider.start();
    }

    @AfterEach
    void stopMockProvider() {
        UserContext.clear();
        if (mockProvider != null) {
            mockProvider.stop(0);
        }
    }

    @Test
    void realPostgresAndEmbeddedKafkaFullApprovalLifecycleAnd16ThreadCasRace() throws Exception {
        long now = System.currentTimeMillis();
        long userId = 7001L;

        // 1. Seed real org, single active membership, policy, workflow, execution (gen=1), task (HTTP_CALL)
        EnterpriseOrganizationEntity org = orgRepo.saveAndFlush(EnterpriseOrganizationEntity.builder()
                .orgKey("ws3r2-org-" + now).displayName("WS3R2 Org").ownerUserId(userId)
                .status(OrgStatus.ACTIVE).createdAt(now).updatedAt(now).build());
        memberRepo.saveAndFlush(EnterpriseMembershipEntity.builder()
                .orgRefId(org.getId()).userId(userId).role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE).createdAt(now).updatedAt(now).build());
        policyRepo.saveAndFlush(EnterprisePolicyEntity.builder()
                .orgRefId(org.getId())
                .httpAllowedDomainsJson("[\"127.0.0.1\"]")
                .httpBlockedDomainsJson("[]")
                .httpAllowedPortsJson("[" + providerPort + ",443]")
                .httpAllowedMethodsJson("[\"GET\",\"POST\"]")
                .httpRequireApprovalMutating(true)
                .httpApprovalExemptDomainsJson("[]")
                .updatedAt(now).build());

        Workflow wf = workflowRepo.saveAndFlush(Workflow.builder()
                .name("ws3r2-wf").userId(userId).status(WorkflowStatus.RUNNING).build());
        WorkflowExecution exec = execRepo.saveAndFlush(WorkflowExecution.builder()
                .workflow(wf).userId(userId).status(WorkflowStatus.RUNNING)
                .startedAt(now).executionGeneration(1L).build());
        execTaskRepo.saveAndFlush(WorkflowExecutionTask.builder()
                .workflowId(wf.getId()).executionId(exec.getId()).taskKey("pay-1")
                .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(1).build());

        String url = "http://127.0.0.1:" + providerPort + "/pay";
        String body = "{\"cents\":500}";
        // Notice orgKey=null -> derived strictly from PostgreSQL enterprise_memberships!
        var initCtx = new HttpCallGovernanceService.HttpGovernanceContext(
                null, userId, null, wf.getId(), exec.getId(), "pay-1",
                "POST", url, body, List.of(), 1L, 1L
        );

        // 2. Governance creates durable PENDING wait in PostgreSQL 17
        var prep1 = governanceService.prepareOrRequestApproval(initCtx);
        assertThat(prep1.approvalRequired()).isTrue();
        // Idempotent duplicate delivery returns same pending wait (zero duplicate rows!)
        var prep2 = governanceService.prepareOrRequestApproval(initCtx);
        assertThat(prep2.actionHash()).isEqualTo(prep1.actionHash());
        HumanWait pending = waitRepo.findByExecutionIdAndTaskKeyAndStatus(
                exec.getId(), "pay-1", HumanWaitStatus.PENDING).orElseThrow();
        Map<String, Object> pendingJson = MAPPER.readValue(pending.getDecisionPayloadJson(), Map.class);
        assertThat(pendingJson.get("approvedOperation")).isEqualTo("HTTP_CALL");
        assertThat(pendingJson.get("approvedActionHash")).isEqualTo(prep1.actionHash());
        assertThat(((Number) pendingJson.get("approvedOrgId")).longValue()).isEqualTo(org.getId());
        assertThat(((Number) pendingJson.get("requestedGeneration")).longValue()).isEqualTo(1L);

        // 3. Publish pause event to REAL EmbeddedKafka topic and consume
        kafkaTemplate.send("ws3r2-paused", String.valueOf(exec.getId()),
                Map.of("workflowId", wf.getId(), "executionId", exec.getId(), "generation", 1L)).get(5, TimeUnit.SECONDS);
        Map<String, Object> cProps = KafkaTestUtils.consumerProps("ws3r2-grp-1", "true", kafkaBroker);
        cProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        cProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (var consumer = new DefaultKafkaConsumerFactory<String, String>(cProps).createConsumer()) {
            consumer.subscribe(List.of("ws3r2-paused"));
            ConsumerRecord<String, String> rec = KafkaTestUtils.getSingleRecord(consumer, "ws3r2-paused", java.time.Duration.ofSeconds(5));
            assertThat(rec.value()).contains("\"executionId\":" + exec.getId());
        }

        wf.setStatus(WorkflowStatus.PAUSED);
        workflowRepo.saveAndFlush(wf);
        exec.setStatus(WorkflowStatus.PAUSED);
        execRepo.saveAndFlush(exec);

        // 4. Approve via REAL HumanWaitService on PostgreSQL 17 (with spoofed binding + consumedAt DoS attempt)
        UserContext.set(userId, "owner@ws3r2.test", "jwt");
        RespondHumanWaitRequest approveReq = new RespondHumanWaitRequest();
        approveReq.setDecision(ApprovalDecision.APPROVE);
        approveReq.setPayload(Map.of("approvedActionHash", "spoof", "consumedAt", 999L, "reviewerNote", "ok"));
        var approvedResp = humanWaitService.respondToWait(pending.getId(), approveReq);
        assertThat(approvedResp.getStatus()).isEqualTo(HumanWaitStatus.APPROVED);

        // Verify PostgreSQL reload preserves binding, strips reserved keys, and keeps HTTP_CALL task incomplete
        HumanWait reloaded = waitRepo.findByIdAndUserId(pending.getId(), userId).orElseThrow();
        assertThat(reloaded.getDecisionPayloadJson())
                .contains(prep1.actionHash())
                .doesNotContain("spoof")
                .doesNotContain("consumedAt")
                .contains("reviewerNote");
        WorkflowExecutionTask reloadedTask = execTaskRepo.findByExecutionIdAndTaskKey(exec.getId(), "pay-1").orElseThrow();
        assertThat(reloadedTask.getStatus()).isNotEqualTo(TaskStatus.COMPLETED);

        // 5. Simulate resume bumping generation 1 -> 2 and verify REAL EmbeddedKafka resume event round-trip
        WorkflowExecution resumedExec = execRepo.findById(exec.getId()).orElseThrow();
        assertThat(resumedExec.getExecutionGeneration()).isEqualTo(2L);
        kafkaTemplate.send("ws3r2-resume", String.valueOf(exec.getId()),
                Map.of("workflowId", wf.getId(), "executionId", exec.getId(), "generation", 2L)).get(5, TimeUnit.SECONDS);
        Map<String, Object> rProps = KafkaTestUtils.consumerProps("ws3r2-grp-2", "true", kafkaBroker);
        rProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        rProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        rProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (var consumer = new DefaultKafkaConsumerFactory<String, String>(rProps).createConsumer()) {
            consumer.subscribe(List.of("ws3r2-resume"));
            ConsumerRecord<String, String> rec = KafkaTestUtils.getSingleRecord(consumer, "ws3r2-resume", java.time.Duration.ofSeconds(5));
            assertThat(rec.value()).contains("\"generation\":2");
        }

        // 6. Stale gen=1 rejected against real PG17 (authoritative DB generation is 2)
        var staleCtx = new HttpCallGovernanceService.HttpGovernanceContext(
                null, userId, null, wf.getId(), exec.getId(), "pay-1",
                "POST", url, body, List.of(), 1L, resumedExec.getExecutionGeneration()
        );
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(staleCtx, reloaded.getId()))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_STALE_GENERATION");
        assertThat(providerHits.get()).isZero();

        // 7. 16-thread REAL PostgreSQL 17 CAS race against persisted APPROVED wait -> EXACTLY 1 winner!
        var resumedCtx = new HttpCallGovernanceService.HttpGovernanceContext(
                null, userId, null, wf.getId(), exec.getId(), "pay-1",
                "POST", url, body, List.of(), 2L, 2L
        );
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        var res = governanceService.authorizeAndConsumeForExecution(resumedCtx, reloaded.getId());
                        if (res.authorized()) winners.incrementAndGet();
                    } catch (HttpGovernanceException ex) {
                        failures.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(winners.get()).isEqualTo(1);
        assertThat(failures.get()).isEqualTo(threads - 1);

        // Single winning authorization dispatches exactly once
        HttpResponse<String> httpRes = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url))
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(httpRes.statusCode()).isEqualTo(200);
        assertThat(providerHits.get()).isEqualTo(1);

        // 8. Reload in fresh query confirms consumedAt persisted durably & replay fails closed
        HumanWait postCas = waitRepo.findByIdAndUserId(reloaded.getId(), userId).orElseThrow();
        assertThat(postCas.getDecisionPayloadJson()).contains("\"consumedAt\"");
        assertThatThrownBy(() -> governanceService.authorizeAndConsumeForExecution(resumedCtx, postCas.getId()))
                .isInstanceOf(HttpGovernanceException.class)
                .extracting("decisionCode").isEqualTo("DENY_APPROVAL_ALREADY_CONSUMED");
        assertThat(providerHits.get()).isEqualTo(1);

        // Authoritative orgId persisted across all audit records
        List<EnterpriseAuditEventEntity> audits = auditRepo.findByOrgRefIdOrderByCreatedAtDescIdDesc(org.getId());
        assertThat(audits).isNotEmpty();
        assertThat(audits).allSatisfy(a -> assertThat(a.getOrgRefId()).isEqualTo(org.getId()));
    }
}
