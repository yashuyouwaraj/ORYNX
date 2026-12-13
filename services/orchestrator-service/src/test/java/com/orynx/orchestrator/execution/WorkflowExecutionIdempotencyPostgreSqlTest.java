package com.orynx.orchestrator.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class WorkflowExecutionIdempotencyPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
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
            .withDatabaseName("orynx_orch_idempotency_test")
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
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Workflow createSampleWorkflow(long userId, String name, Integer maxConcurrentExecutions) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hello"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Idempotency test");
        req.setTasks(List.of(task));
        Workflow created = workflowService.createWorkflow(req, userId);
        if (maxConcurrentExecutions != null) {
            created.setMaxConcurrentExecutions(maxConcurrentExecutions);
            created = workflowRepository.save(created);
        }
        return created;
    }

    private long countOutboxExecutionRequests(Long workflowId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orchestrator_outbox_events WHERE aggregate_id = ? AND event_type = 'WorkflowExecutionRequestEvent'",
                Long.class,
                String.valueOf(workflowId)
        );
        return count != null ? count : 0L;
    }

    @Test
    void replayAndDifferentKeysAndMissingKeyAndCrossScopeIsolation() throws Exception {
        long user1 = 301L;
        long user2 = 302L;
        String user1Jwt = mintJwt(user1);
        String user2Jwt = mintJwt(user2);

        Workflow wf1 = createSampleWorkflow(user1, "Idem WF 1", 5);
        Workflow wf2 = createSampleWorkflow(user1, "Idem WF 2", 5);
        Workflow wfUser2 = createSampleWorkflow(user2, "Idem WF User2", 5);

        // 1. First request with Idempotency-Key creates 1 execution + 1 outbox event
        MvcResult first = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf1.getId())
                        .header("Authorization", user1Jwt)
                        .header("Idempotency-Key", "order-run-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":{\"orderId\":42}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isNumber())
                .andReturn();
        long firstExecId = objectMapper.readTree(first.getResponse().getContentAsString()).get("id").asLong();

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).hasSize(1);
        assertThat(countOutboxExecutionRequests(wf1.getId())).isEqualTo(1L);

        // 2. Replay with the same Idempotency-Key returns the exact same execution ID and writes no duplicate execution/outbox row
        MvcResult replay = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf1.getId())
                        .header("Authorization", user1Jwt)
                        .header("Idempotency-Key", "  order-run-001  ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":{\"orderId\":42}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstExecId))
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()).get("id").asLong())
                .isEqualTo(firstExecId);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).hasSize(1);
        assertThat(countOutboxExecutionRequests(wf1.getId())).isEqualTo(1L);

        // 3. Different Idempotency-Key creates a distinct execution + outbox event
        MvcResult second = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf1.getId())
                        .header("Authorization", user1Jwt)
                        .header("Idempotency-Key", "order-run-002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":{\"orderId\":43}}"))
                .andExpect(status().isOk())
                .andReturn();
        long secondExecId = objectMapper.readTree(second.getResponse().getContentAsString()).get("id").asLong();
        assertThat(secondExecId).isNotEqualTo(firstExecId);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).hasSize(2);
        assertThat(countOutboxExecutionRequests(wf1.getId())).isEqualTo(2L);

        // 4. Missing Idempotency-Key preserves existing behavior (each request starts a new execution)
        MvcResult noKey1 = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf1.getId())
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult noKey2 = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf1.getId())
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long noKeyId1 = objectMapper.readTree(noKey1.getResponse().getContentAsString()).get("id").asLong();
        long noKeyId2 = objectMapper.readTree(noKey2.getResponse().getContentAsString()).get("id").asLong();
        assertThat(noKeyId1).isNotEqualTo(noKeyId2);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).hasSize(4);

        // 5. Same key on a different workflow or different user is independently scoped
        MvcResult otherWf = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf2.getId())
                        .header("Authorization", user1Jwt)
                        .header("Idempotency-Key", "order-run-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long otherWfExecId = objectMapper.readTree(otherWf.getResponse().getContentAsString()).get("id").asLong();
        assertThat(otherWfExecId).isNotEqualTo(firstExecId);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf2.getId())).hasSize(1);

        MvcResult otherUser = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wfUser2.getId())
                        .header("Authorization", user2Jwt)
                        .header("Idempotency-Key", "order-run-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long otherUserExecId = objectMapper.readTree(otherUser.getResponse().getContentAsString()).get("id").asLong();
        assertThat(otherUserExecId).isNotEqualTo(firstExecId);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wfUser2.getId())).hasSize(1);
    }

    @Test
    void replaySucceedsEvenWhenMaxConcurrentExecutionsIsOne() throws Exception {
        long userId = 303L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Single Slot Idem WF", 1);

        MvcResult first = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                        .header("Authorization", jwt)
                        .header("Idempotency-Key", "single-slot-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long firstExecId = objectMapper.readTree(first.getResponse().getContentAsString()).get("id").asLong();

        // Replay must return the existing RUNNING execution rather than failing maxConcurrentExecutions=1
        mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                        .header("Authorization", jwt)
                        .header("Idempotency-Key", "single-slot-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstExecId));

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
        assertThat(countOutboxExecutionRequests(wf.getId())).isEqualTo(1L);
    }

    @Test
    void concurrentDuplicateRequestsCreateOnlyOneExecutionAndOutboxEvent() throws Exception {
        long userId = 304L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Concurrent Idem WF", 5);

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Long>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    MvcResult res = mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                                    .header("Authorization", jwt)
                                    .header("Idempotency-Key", "concurrent-burst-001")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"input\":{\"batch\":1}}"))
                            .andExpect(status().isOk())
                            .andReturn();
                    JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
                    return json.get("id").asLong();
                });
            }

            List<Future<Long>> futures = new ArrayList<>();
            for (Callable<Long> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Long> returnedIds = new ArrayList<>();
            for (Future<Long> future : futures) {
                returnedIds.add(future.get(15, TimeUnit.SECONDS));
            }
            assertThat(returnedIds).hasSize(threads);
            assertThat(returnedIds).containsOnly(returnedIds.get(0));
            assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
            assertThat(countOutboxExecutionRequests(wf.getId())).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nullableUserWorkflow_SameIdempotencyKeyCreatesOnlyOneExecution() {
        // Legacy workflows can have workflows.user_id IS NULL (V1 column is nullable and
        // V15's unique index excludes NULL-user rows). The execution is stamped with
        // workflow.user_id, so idempotent replay must still collapse to one execution.
        Workflow wf = createSampleWorkflow(910L, "Nullable User Idem WF", 5);
        jdbcTemplate.update("UPDATE workflows SET user_id = NULL WHERE id = ?", wf.getId());

        var first = workflowService.startTriggeredExecution(
                wf.getId(), null, null, false, "schedule:9101:1700000000000", "SCHEDULE");
        var second = workflowService.startTriggeredExecution(
                wf.getId(), null, null, false, "schedule:9101:1700000000000", "SCHEDULE");

        assertThat(second.getId()).isEqualTo(first.getId());
        var executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getUserId()).isNull();
        assertThat(executions.get(0).getIdempotencyKey()).isEqualTo("schedule:9101:1700000000000");
        assertThat(countOutboxExecutionRequests(wf.getId())).isEqualTo(1L);
    }

    @Test
    void invalidOrOversizedKeysReturnBadRequestWithoutCreatingExecutions() throws Exception {
        long userId = 305L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Invalid Key Idem WF", 5);

        mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                        .header("Authorization", jwt)
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Idempotency-Key header must not be blank"));

        mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                        .header("Authorization", jwt)
                        .header("Idempotency-Key", "x".repeat(129))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Idempotency-Key header must not exceed 128 characters"));

        mockMvc.perform(post("/api/v1/workflows/{id}/executions", wf.getId())
                        .header("Authorization", jwt)
                        .header("Idempotency-Key", "invalid key with spaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Idempotency-Key header contains invalid characters"));

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
        assertThat(countOutboxExecutionRequests(wf.getId())).isZero();
    }
}
