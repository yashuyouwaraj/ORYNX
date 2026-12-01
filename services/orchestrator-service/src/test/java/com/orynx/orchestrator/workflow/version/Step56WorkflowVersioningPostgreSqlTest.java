package com.orynx.orchestrator.workflow.version;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.exception.WorkflowVersionConflictException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.outbox.OrchestratorOutboxEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.orchestrator.workflow.task.WorkflowTaskDependencyRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 56: PostgreSQL 17 Testcontainers integration test verifying:
 * - Flyway V5 migration + Hibernate ddl-auto=validate + OrchestratorSchemaInvariantVerifier
 * - DB-level immutability trigger on workflow_versions
 * - Scenario 1 (normal versioning), Scenario 2 (in-flight edit), Scenario 3 (retry pinning)
 * - Scenario 5 (concurrent editing conflict), Scenario 7 (ownership isolation)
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
        "spring.kafka.listener.auto-startup=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step56WorkflowVersioningPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZone() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_step56")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        String publicPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(RSA_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> publicPem);
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowVersionRepository workflowVersionRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private WorkflowTaskDependencyRepository workflowTaskDependencyRepository;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private com.orynx.orchestrator.kafka.KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        jdbcTemplate.update("UPDATE workflows SET current_version_id = NULL");
        outboxRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM execution_events");
        workflowExecutionRepository.deleteAll();
        workflowTaskDependencyRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowVersionRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String generateToken(long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject("tenant-" + userId + "@orynx.test")
                .claim("userId", userId)
                .claim("tokenType", "USER")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600000L))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private CreateWorkflowRequest buildWorkflowReq(String name, String taskKey, String taskName) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey(taskKey);
        task.setName(taskName);
        task.setTaskType("ECHO");
        task.setConfig(Map.of("message", "hello-" + taskKey));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Step 56 test goal");
        req.setTasks(List.of(task));
        return req;
    }

    private UpdateWorkflowRequest buildUpdateReq(String name, String taskKey, String taskName, int expectedVersion) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey(taskKey);
        task.setName(taskName);
        task.setTaskType("NOOP");
        task.setConfig(Map.of("delayMs", 10));

        UpdateWorkflowRequest req = new UpdateWorkflowRequest();
        req.setName(name);
        req.setGoal("Updated goal v" + (expectedVersion + 1));
        req.setExpectedVersion(expectedVersion);
        req.setTasks(List.of(task));
        return req;
    }

    @Test
    void workflowVersionsAreImmutableAtDatabaseLevelAndBackfillSafe() {
        Workflow created = workflowService.createWorkflow(buildWorkflowReq("wf-imm", "t-v1", "Task V1"), 101L);
        assertThat(created.getCurrentVersion()).isEqualTo(1);
        assertThat(created.getCurrentVersionId()).isNotNull();

        assertThatThrownBy(() ->
                jdbcTemplate.update("UPDATE workflow_versions SET name = 'mutated' WHERE workflow_id = ?", created.getId())
        ).isInstanceOf(DataAccessException.class);
    }

    @Test
    void scenario1And2_inFlightEditPreservesV1ExecutionAndSubsequentExecutionUsesV2() throws Exception {
        Workflow wf = workflowService.createWorkflow(buildWorkflowReq("wf-s12", "step-v1", "Step V1"), 101L);
        Workflow startedV1 = workflowService.startWorkflow(wf.getId(), 101L);
        assertThat(startedV1.getStatus()).isEqualTo(WorkflowStatus.RUNNING);

        WorkflowExecution exec1 = workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(wf.getId()).orElseThrow();
        assertThat(exec1.getVersionNumber()).isEqualTo(1);
        assertThat(exec1.getVersionId()).isEqualTo(wf.getCurrentVersionId());

        // Edit to V2 while V1 is RUNNING
        WorkflowVersionDetailResponse v2 = workflowService.updateWorkflow(
                wf.getId(),
                buildUpdateReq("wf-s12-v2", "step-v2", "Step V2", 1),
                101L
        );
        assertThat(v2.getVersionNumber()).isEqualTo(2);

        // V1 execution remains bound to V1 and active workflow_tasks were NOT overwritten
        WorkflowExecution exec1After = workflowExecutionRepository.findById(exec1.getId()).orElseThrow();
        assertThat(exec1After.getVersionNumber()).isEqualTo(1);
        assertThat(workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(wf.getId()))
                .extracting("taskKey")
                .containsExactly("step-v1");

        // Mark V1 completed and start a new execution -> must pin to V2
        Workflow latestWf = workflowRepository.findById(wf.getId()).orElseThrow();
        latestWf.setStatus(WorkflowStatus.COMPLETED);
        workflowRepository.save(latestWf);

        var exec2Resp = workflowService.startExecution(wf.getId(), new StartWorkflowExecutionRequest(), 101L);
        assertThat(exec2Resp.getVersionNumber()).isEqualTo(2);
        assertThat(exec2Resp.getVersionId()).isEqualTo(v2.getId());

        List<OrchestratorOutboxEvent> outbox = outboxRepository.findAll();
        OrchestratorOutboxEvent latestEvent = outbox.get(outbox.size() - 1);
        WorkflowExecutionRequestEvent dispatched = objectMapper.readValue(latestEvent.getPayloadJson(), WorkflowExecutionRequestEvent.class);
        assertThat(dispatched.getVersionNumber()).isEqualTo(2);
        assertThat(dispatched.getTasks()).extracting(t -> t.getTaskKey()).containsExactly("step-v2");
    }

    @Test
    void scenario3_retryRemainsPinnedToOriginalV1EvenAfterV2Exists() throws Exception {
        Workflow wf = workflowService.createWorkflow(buildWorkflowReq("wf-retry", "orig-v1", "Original V1"), 101L);
        workflowService.startWorkflow(wf.getId(), 101L);

        // Simulate failure of V1 execution
        Workflow running = workflowRepository.findById(wf.getId()).orElseThrow();
        running.setStatus(WorkflowStatus.FAILED);
        workflowRepository.save(running);

        // Edit to V2 before retrying V1
        workflowService.updateWorkflow(
                wf.getId(),
                buildUpdateReq("wf-retry-v2", "new-v2", "New V2", 1),
                101L
        );

        // Retry failed V1 workflow -> MUST stay pinned to V1!
        workflowService.retryWorkflow(wf.getId(), 101L);
        WorkflowExecution retryExec = workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(wf.getId()).orElseThrow();
        assertThat(retryExec.getVersionNumber()).isEqualTo(1);
        assertThat(retryExec.getExecutionGeneration()).isEqualTo(2L);

        List<OrchestratorOutboxEvent> outbox = outboxRepository.findAll();
        OrchestratorOutboxEvent retryOutbox = outbox.get(outbox.size() - 1);
        WorkflowExecutionRequestEvent dispatched = objectMapper.readValue(retryOutbox.getPayloadJson(), WorkflowExecutionRequestEvent.class);
        assertThat(dispatched.getExecutionMode()).isEqualTo("RETRY");
        assertThat(dispatched.getVersionNumber()).isEqualTo(1);
        assertThat(dispatched.getTasks()).extracting(t -> t.getTaskKey()).containsExactly("orig-v1");
    }

    @Test
    void scenario5_concurrentEditsEnforceOptimisticConcurrencyAndUniqueVersionNumbers() throws Exception {
        Workflow wf = workflowService.createWorkflow(buildWorkflowReq("wf-conc", "t1", "T1"), 101L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Callable<String> task = () -> {
            ready.countDown();
            go.await();
            try {
                workflowService.updateWorkflow(wf.getId(), buildUpdateReq("wf-conc-edit", "t2", "T2", 1), 101L);
                return "SUCCESS";
            } catch (WorkflowVersionConflictException e) {
                return "CONFLICT";
            }
        };

        Future<String> f1 = pool.submit(task);
        Future<String> f2 = pool.submit(task);
        ready.await();
        go.countDown();

        List<String> outcomes = new ArrayList<>(List.of(f1.get(), f2.get()));
        pool.shutdown();

        assertThat(outcomes).containsExactlyInAnyOrder("SUCCESS", "CONFLICT");
        assertThat(workflowVersionRepository.findByWorkflowIdOrderByVersionNumberDesc(wf.getId())).hasSize(2);
    }

    @Test
    void scenario7_ownershipIsolationAndHttp409ConflictContract() throws Exception {
        Workflow wf = workflowService.createWorkflow(buildWorkflowReq("wf-own", "t1", "T1"), 101L);
        String ownerToken = generateToken(101L);
        String otherToken = generateToken(202L);

        // Other user cannot list versions, inspect version, edit, or start execution
        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/versions")
                        .header("Authorization", "Bearer " + otherToken)
                        .header("X-User-Id", "202"))
                .andExpect(status().isNotFound());

        assertThatThrownBy(() -> workflowService.getWorkflowVersion(wf.getId(), 1, 202L))
                .isInstanceOf(WorkflowNotFoundException.class);
        assertThatThrownBy(() -> workflowService.updateWorkflow(wf.getId(), buildUpdateReq("hack", "t2", "T2", 1), 202L))
                .isInstanceOf(WorkflowNotFoundException.class);

        // Owner gets version list and v1 detail
        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/versions")
                        .header("Authorization", "Bearer " + ownerToken)
                        .header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].versionNumber").value(1))
                .andExpect(jsonPath("$[0].current").value(true));

        // Stale expectedVersion returns HTTP 409 Conflict
        String staleBody = """
                {"name":"stale","goal":"g","expectedVersion":99,"tasks":[{"taskKey":"t1","name":"T1","taskType":"NOOP"}]}
                """;
        mockMvc.perform(put("/api/v1/workflows/" + wf.getId())
                        .header("Authorization", "Bearer " + ownerToken)
                        .header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(staleBody))
                .andExpect(status().isConflict());
    }
}
