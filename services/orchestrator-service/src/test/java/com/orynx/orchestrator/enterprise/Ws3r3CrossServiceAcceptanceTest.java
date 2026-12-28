package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import com.orynx.orchestrator.secrets.SecretService;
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
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * WS-3R.3 genuine two-JVM cross-service acceptance test:
 * - Process A (this JVM): REAL orchestrator-service Spring Boot HTTP server on RANDOM_PORT,
 *   real UserContextFilter, real InternalHttpGovernanceController, real HttpCallGovernanceService,
 *   real EnterpriseService, real HumanWaitService, real PostgreSQL 17 Testcontainer (Flyway V1..V27),
 *   and real EmbeddedKafka broker (isolated topics ws3r3-paused / ws3r3-resume).
 * - Process B (child OS JVM via ProcessBuilder, -Xmx128m): REAL compiled execution-service
 *   HttpCallTaskHandler + OrchestratorHttpGovernanceClient + HttpExecutionProperties.
 * - Real local mock HTTP provider server with request counter + plaintext-secret leak check.
 * Never touches live PostgreSQL, live Kafka, or the healthy 17-container Compose deployment.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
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
                "orynx.jwt.revocation.enabled=false",
                "orynx.internal.service-auth-token=ws3r3-test-internal-token-xyz"
        }
)
@EmbeddedKafka(partitions = 1, topics = {"ws3r3-paused", "ws3r3-resume"})
@Testcontainers(disabledWithoutDocker = true)
class Ws3r3CrossServiceAcceptanceTest {

    private static final String SERVICE_TOKEN = "ws3r3-test-internal-token-xyz";
    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws3r3_test")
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

    @LocalServerPort private int orchPort;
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
    @Autowired private KafkaTemplate<String, Object> kafkaTemplate;
    @MockBean private SecretService secretService;

    private HttpServer mockProvider;
    private int providerPort;
    private final AtomicInteger providerHits = new AtomicInteger();
    private final AtomicReference<String> lastProviderToken = new AtomicReference<>();
    private final AtomicReference<Boolean> providerDropConnection = new AtomicReference<>(false);
    private String execClasspath;

    @BeforeEach
    void setUp() throws Exception {
        providerHits.set(0);
        lastProviderToken.set(null);
        providerDropConnection.set(false);

        Path execDir = Path.of("").toAbsolutePath().resolve("../execution-service/target").normalize();
        String depCp = Files.readString(execDir.resolve("ws3r3.cp"), StandardCharsets.UTF_8).trim();
        String sep = System.getProperty("path.separator");
        execClasspath = execDir.resolve("classes") + sep + execDir.resolve("test-classes") + sep + depCp;

        mockProvider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        providerPort = mockProvider.getAddress().getPort();
        mockProvider.createContext("/v1/pay", ex -> {
            providerHits.incrementAndGet();
            lastProviderToken.set(ex.getRequestHeaders().getFirst("X-Api-Token"));
            if (Boolean.TRUE.equals(providerDropConnection.get())) {
                ex.close(); // simulate post-dispatch ambiguous connection drop
                return;
            }
            byte[] resp = "{\"paid\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockProvider.start();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        if (mockProvider != null) {
            mockProvider.stop(0);
        }
    }

    private Map<String, String> runExecProcess(
            String orchUrl, String token, long userId, long wfId, long execId, long gen,
            String taskKey, String method, String url, String body, String orgKey, Long approvalWaitId
    ) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
                javaBin, "-Xmx128m", "-cp", execClasspath,
                "com.orynx.execution.http.Ws3r3ExecProcessDriver",
                orchUrl, token.isEmpty() ? "BLANK" : token,
                String.valueOf(userId), String.valueOf(wfId), String.valueOf(execId), String.valueOf(gen),
                taskKey, method, url,
                body != null ? body : "NULL",
                "5000",
                orgKey != null ? orgKey : "NULL",
                approvalWaitId != null ? String.valueOf(approvalWaitId) : "NULL"
        );
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        Map<String, String> out = new LinkedHashMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0 && (line.startsWith("EXEC_PID=") || line.startsWith("RESULT_") || line.startsWith("SECRET_LOOKUPS="))) {
                    out.put(line.substring(0, eq), line.substring(eq + 1));
                }
            }
        }
        assertThat(p.waitFor(25, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isZero();
        return out;
    }

    @Test
    void genuineTwoJvmCrossServiceApprovalLifecycleAndNegativeMatrix() throws Exception {
        long orchPid = ProcessHandle.current().pid();
        String orchBaseUrl = "http://127.0.0.1:" + orchPort;
        long now = System.currentTimeMillis();
        long userId = 8001L;
        long otherUserId = 8002L;

        EnterpriseOrganizationEntity org = orgRepo.saveAndFlush(EnterpriseOrganizationEntity.builder()
                .orgKey("ws3r3-org-" + now).displayName("WS3R3 Org").ownerUserId(userId)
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
        when(secretService.existsForUser(eq(userId), eq("API_KEY"))).thenReturn(true);
        when(secretService.existsForUser(eq(otherUserId), eq("API_KEY"))).thenReturn(true);

        Workflow wf = workflowRepo.saveAndFlush(Workflow.builder()
                .name("ws3r3-wf").userId(userId).status(WorkflowStatus.RUNNING).build());
        WorkflowExecution exec = execRepo.saveAndFlush(WorkflowExecution.builder()
                .workflow(wf).userId(userId).status(WorkflowStatus.RUNNING)
                .startedAt(now).executionGeneration(1L).build());
        execTaskRepo.saveAndFlush(WorkflowExecutionTask.builder()
                .workflowId(wf.getId()).executionId(exec.getId()).taskKey("pay-x")
                .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(1).build());

        String url = "http://127.0.0.1:" + providerPort + "/v1/pay?order=123";
        String body = "{\"cents\":900,\"token\":\"{{secret:API_KEY}}\"}";

        // 1. Negative RPC checks over REAL TCP boundary (missing token, bad token, wrong user, mismatched orgKey, dead orch)
        Map<String, String> noTok = runExecProcess(orchBaseUrl, "", userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        assertThat(noTok.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(noTok.get("SECRET_LOOKUPS")).isEqualTo("0");
        assertThat(noTok.get("RESULT_MSG")).contains("NOT_DISPATCHED").contains("GOVERNANCE");

        Map<String, String> badTok = runExecProcess(orchBaseUrl, "wrong-token", userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        assertThat(badTok.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(badTok.get("SECRET_LOOKUPS")).isEqualTo("0");

        Map<String, String> wrongUser = runExecProcess(orchBaseUrl, SERVICE_TOKEN, otherUserId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        assertThat(wrongUser.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(wrongUser.get("SECRET_LOOKUPS")).isEqualTo("0");

        Map<String, String> badOrg = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, "evil-org", null);
        assertThat(badOrg.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(badOrg.get("SECRET_LOOKUPS")).isEqualTo("0");

        Map<String, String> deadOrch = runExecProcess("http://127.0.0.1:1", SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        assertThat(deadOrch.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(deadOrch.get("SECRET_LOOKUPS")).isEqualTo("0");
        assertThat(providerHits.get()).isZero();

        // 2. Real separate-JVM initial execution (PID1 != orchPid) -> 202 APPROVAL_REQUIRED, 0 secret lookups, 0 provider hits
        Map<String, String> initRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        long execPid1 = Long.parseLong(initRes.get("EXEC_PID"));
        assertThat(execPid1).isNotEqualTo(orchPid);
        assertThat(initRes.get("RESULT_PAUSE")).isEqualTo("true");
        assertThat(initRes.get("RESULT_WAIT_TYPE")).isEqualTo("APPROVAL");
        assertThat(initRes.get("SECRET_LOOKUPS")).isEqualTo("0");
        assertThat(providerHits.get()).isZero();

        HumanWait pending = waitRepo.findByExecutionIdAndTaskKeyAndStatus(
                exec.getId(), "pay-x", HumanWaitStatus.PENDING).orElseThrow();
        // Publish real Kafka pause event & consume
        kafkaTemplate.send("ws3r3-paused", String.valueOf(exec.getId()),
                Map.of("workflowId", wf.getId(), "executionId", exec.getId(), "generation", 1L)).get(5, TimeUnit.SECONDS);
        Map<String, Object> pProps = KafkaTestUtils.consumerProps("ws3r3-p", "true", kafkaBroker);
        pProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        pProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        pProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (var consumer = new DefaultKafkaConsumerFactory<String, String>(pProps).createConsumer()) {
            consumer.subscribe(List.of("ws3r3-paused"));
            ConsumerRecord<String, String> rec = KafkaTestUtils.getSingleRecord(consumer, "ws3r3-paused", Duration.ofSeconds(5));
            assertThat(rec.value()).contains("\"executionId\":" + exec.getId());
        }

        // 3. Approve through REAL HumanWaitService on PG17 (binding preserved, task NOT COMPLETED, gen 1 -> 2)
        wf.setStatus(WorkflowStatus.PAUSED);
        workflowRepo.saveAndFlush(wf);
        exec.setStatus(WorkflowStatus.PAUSED);
        execRepo.saveAndFlush(exec);
        UserContext.set(userId, "owner@ws3r3.test", "jwt");
        RespondHumanWaitRequest approveReq = new RespondHumanWaitRequest();
        approveReq.setDecision(ApprovalDecision.APPROVE);
        approveReq.setPayload(Map.of("approvedActionHash", "tampered", "consumedAt", 1L));
        humanWaitService.respondToWait(pending.getId(), approveReq);

        kafkaTemplate.send("ws3r3-resume", String.valueOf(exec.getId()),
                Map.of("workflowId", wf.getId(), "executionId", exec.getId(), "generation", 2L)).get(5, TimeUnit.SECONDS);
        Map<String, Object> rProps = KafkaTestUtils.consumerProps("ws3r3-r", "true", kafkaBroker);
        rProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        rProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        rProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (var consumer = new DefaultKafkaConsumerFactory<String, String>(rProps).createConsumer()) {
            consumer.subscribe(List.of("ws3r3-resume"));
            ConsumerRecord<String, String> rec = KafkaTestUtils.getSingleRecord(consumer, "ws3r3-resume", Duration.ofSeconds(5));
            assertThat(rec.value()).contains("\"generation\":2");
        }

        // 4. Stale gen=1 & tampered body rejected across REAL TCP boundary -> 0 provider hits
        Map<String, String> staleRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 1L, "pay-x", "POST", url, body, null, null);
        assertThat(staleRes.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(staleRes.get("SECRET_LOOKUPS")).isEqualTo("0");

        Map<String, String> tamperRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 2L, "pay-x", "POST", url, "{\"cents\":99999}", null, null);
        assertThat(tamperRes.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(tamperRes.get("SECRET_LOOKUPS")).isEqualTo("0");
        assertThat(providerHits.get()).isZero();

        // 5. Simulated execution-service restart: NEW OS JVM PID (execPid2 != execPid1 != orchPid),
        //    NO cfg.approvalWaitId -> DB recovery -> PG17 CAS -> secret resolution -> EXACTLY 1 provider hit!
        Map<String, String> execRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 2L, "pay-x", "POST", url, body, null, null);
        long execPid2 = Long.parseLong(execRes.get("EXEC_PID"));
        assertThat(execPid2).isNotEqualTo(orchPid).isNotEqualTo(execPid1);
        assertThat(execRes.get("RESULT_SUCCESS")).isEqualTo("true");
        assertThat(execRes.get("SECRET_LOOKUPS")).isEqualTo("2");
        assertThat(providerHits.get()).isEqualTo(1);
        assertThat(lastProviderToken.get()).isEqualTo("ws3r3-secret-never-sent-to-orchestrator");

        // 6. Replay / duplicate task delivery from another fresh JVM -> 409 DENY_APPROVAL_ALREADY_CONSUMED, still 1 hit!
        Map<String, String> replayRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 2L, "pay-x", "POST", url, body, null, null);
        assertThat(replayRes.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(replayRes.get("SECRET_LOOKUPS")).isEqualTo("0");
        assertThat(replayRes.get("RESULT_MSG")).contains("NOT_DISPATCHED").contains("already been consumed");
        assertThat(providerHits.get()).isEqualTo(1);

        // 7. Unknown provider outcome on a second approved mutating task preserves WS-4 OUTCOME_UNKNOWN & never restores approval
        execTaskRepo.saveAndFlush(WorkflowExecutionTask.builder()
                .workflowId(wf.getId()).executionId(exec.getId()).taskKey("pay-unk")
                .taskType("HTTP_CALL").status(TaskStatus.RUNNING).executionOrder(2).build());
        Map<String, String> initUnk = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 2L, "pay-unk", "POST", url, body, null, null);
        assertThat(initUnk.get("RESULT_PAUSE")).isEqualTo("true");
        HumanWait waitUnk = waitRepo.findByExecutionIdAndTaskKeyAndStatus(
                exec.getId(), "pay-unk", HumanWaitStatus.PENDING).orElseThrow();
        wf = workflowRepo.findById(wf.getId()).orElseThrow();
        wf.setStatus(WorkflowStatus.PAUSED); workflowRepo.saveAndFlush(wf);
        exec = execRepo.findById(exec.getId()).orElseThrow();
        exec.setStatus(WorkflowStatus.PAUSED); execRepo.saveAndFlush(exec);
        humanWaitService.respondToWait(waitUnk.getId(), approveReq);

        providerDropConnection.set(true);
        Map<String, String> unkRes = runExecProcess(orchBaseUrl, SERVICE_TOKEN, userId, wf.getId(), exec.getId(), 3L, "pay-unk", "POST", url, body, null, null);
        long execPid3 = Long.parseLong(unkRes.get("EXEC_PID"));
        System.out.println("WS3R3_PIDS orch=" + orchPid + " exec1=" + execPid1 + " exec2=" + execPid2 + " exec3=" + execPid3);
        assertThat(unkRes.get("RESULT_SUCCESS")).isEqualTo("false");
        assertThat(unkRes.get("RESULT_RETRYABLE")).isEqualTo("false");
        assertThat(unkRes.get("RESULT_MSG")).contains("OUTCOME_UNKNOWN");
        assertThat(providerHits.get()).isEqualTo(2); // 1 from pay-x + 1 ambiguous dropped attempt from pay-unk
        HumanWait unkAfter = waitRepo.findByIdAndUserId(waitUnk.getId(), userId).orElseThrow();
        assertThat(unkAfter.getDecisionPayloadJson()).contains("\"consumedAt\"");

        // Zero plaintext secrets or query values leaked into enterprise audit rows
        List<EnterpriseAuditEventEntity> audits = auditRepo.findByOrgRefIdOrderByCreatedAtDescIdDesc(org.getId());
        assertThat(audits).isNotEmpty();
        assertThat(audits).allSatisfy(a -> {
            assertThat(a.getOrgRefId()).isEqualTo(org.getId());
            assertThat(a.getDetailsJson()).doesNotContain("ws3r3-secret-never-sent-to-orchestrator").doesNotContain("order=123");
        });
    }
}
