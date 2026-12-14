package com.orynx.orchestrator.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
        "orynx.chain.poller.enabled=false",
        "orynx.forms.poller.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class FormTriggerPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_form_test")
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
    private FormSubmissionDispatcher submissionDispatcher;

    @Autowired
    private FormSubmissionStore submissionStore;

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

    private Workflow createSampleWorkflow(long userId, String name) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hello"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Form trigger test");
        req.setTasks(List.of(task));
        return workflowService.createWorkflow(req, userId);
    }

    private long countOutboxRequests(Long workflowId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orchestrator_outbox_events WHERE aggregate_id = ? AND event_type = 'WorkflowExecutionRequestEvent'",
                Long.class,
                String.valueOf(workflowId)
        );
        return count != null ? count : 0L;
    }

    @Test
    void formTriggerLifecyclePublicSubmissionIdempotencyAndValidation() throws Exception {
        long user1 = 501L;
        long user2 = 502L;
        String user1Jwt = mintJwt(user1);
        String user2Jwt = mintJwt(user2);

        Workflow wf1 = createSampleWorkflow(user1, "Contact Intake WF");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "contact-intake",
                  "name": "Contact Intake",
                  "description": "Public lead intake form",
                  "fields": [
                    {"name": "email", "label": "Work Email", "type": "email", "required": true},
                    {"name": "seats", "label": "Team Size", "type": "number", "required": true},
                    {"name": "plan", "label": "Plan", "type": "select", "required": true, "options": ["starter", "enterprise"]}
                  ]
                }
                """.formatted(wf1.getId());

        // Cross-owner workflow rejected
        mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", user2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isNotFound());

        // Owner creates form trigger
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.formKey").value("contact-intake"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // Owner lists triggers; user2 cannot see or disable user1's trigger
        mockMvc.perform(get("/api/v1/forms/triggers").header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(triggerId));
        mockMvc.perform(post("/api/v1/forms/triggers/{id}/disable", triggerId).header("Authorization", user2Jwt))
                .andExpect(status().isNotFound());

        // Public metadata endpoint (unauthenticated) returns schema without leaking userId/workflowId
        MvcResult publicMeta = mockMvc.perform(get("/api/v1/forms/public/contact-intake"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.formKey").value("contact-intake"))
                .andExpect(jsonPath("$.fields.length()").value(3))
                .andReturn();
        JsonNode metaJson = objectMapper.readTree(publicMeta.getResponse().getContentAsString());
        assertThat(metaJson.has("userId")).isFalse();
        assertThat(metaJson.has("workflowId")).isFalse();

        // Missing Idempotency-Key returns 400 and creates 0 executions
        mockMvc.perform(post("/api/v1/forms/submit/contact-intake")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"lead@orynx.io\",\"seats\":10,\"plan\":\"enterprise\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Idempotency-Key header is required for form submissions"));

        // Invalid field value returns 400 and creates 0 executions
        mockMvc.perform(post("/api/v1/forms/submit/contact-intake")
                        .header("Idempotency-Key", "sub-invalid-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bad\",\"seats\":10,\"plan\":\"enterprise\"}"))
                .andExpect(status().isBadRequest());
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).isEmpty();

        // Valid public submission dispatches 1 execution + 1 outbox event
        MvcResult submitRes = mockMvc.perform(post("/api/v1/forms/submit/contact-intake")
                        .header("Idempotency-Key", "sub-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"lead@orynx.io\",\"seats\":10,\"plan\":\"enterprise\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.executionId").isNumber())
                .andReturn();
        long executionId = objectMapper.readTree(submitRes.getResponse().getContentAsString()).get("executionId").asLong();

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId());
        assertThat(executions).hasSize(1);
        JsonNode inputJson = objectMapper.readTree(executions.get(0).getInputJson());
        assertThat(inputJson.get("_trigger").get("source").asText()).isEqualTo("FORM_SUBMISSION");
        assertThat(inputJson.get("_trigger").get("formKey").asText()).isEqualTo("contact-intake");
        assertThat(inputJson.get("form").get("email").asText()).isEqualTo("lead@orynx.io");
        assertThat(countOutboxRequests(wf1.getId())).isEqualTo(1L);

        // Replay with same Idempotency-Key returns 200 DUPLICATE with same executionId and no extra dispatch
        mockMvc.perform(post("/api/v1/forms/submit/contact-intake")
                        .header("Idempotency-Key", "sub-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"lead@orynx.io\",\"seats\":10,\"plan\":\"enterprise\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.executionId").value(executionId));
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf1.getId())).hasSize(1);
        assertThat(countOutboxRequests(wf1.getId())).isEqualTo(1L);

        // Submission audit history visible to owner
        mockMvc.perform(get("/api/v1/forms/triggers/{id}/submissions", triggerId)
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].submissionKey").value("sub-001"))
                .andExpect(jsonPath("$.content[0].status").value("DISPATCHED"))
                .andExpect(jsonPath("$.content[0].executionId").value(executionId));

        // Disable rejects public metadata & submissions with 409
        mockMvc.perform(post("/api/v1/forms/triggers/{id}/disable", triggerId)
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(get("/api/v1/forms/public/contact-intake"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/forms/submit/contact-intake")
                        .header("Idempotency-Key", "sub-002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"lead@orynx.io\",\"seats\":10,\"plan\":\"enterprise\"}"))
                .andExpect(status().isConflict());

        // Enable + delete
        mockMvc.perform(post("/api/v1/forms/triggers/{id}/enable", triggerId)
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
        mockMvc.perform(delete("/api/v1/forms/triggers/{id}", triggerId)
                        .header("Authorization", user1Jwt))
                .andExpect(status().isNoContent());
    }

    private long registerSimpleFormTrigger(String jwt, Long workflowId, String formKey) throws Exception {
        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "%s",
                  "name": "Form %s",
                  "fields": [
                    {"name": "email", "label": "Email", "type": "email", "required": true}
                  ]
                }
                """.formatted(workflowId, formKey, formKey);
        MvcResult res = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    @Test
    void crashAfterDurableClaimBeforeExecutionStartRecoversExactlyOnce() throws Exception {
        long userId = 503L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Crash Recovery Form WF");
        long triggerId = registerSimpleFormTrigger(jwt, wf.getId(), "crash-recovery-form");

        // Simulate a process crash immediately after durable CLAIMED insert and before startExecution
        jdbcTemplate.update(
                """
                INSERT INTO form_submissions (
                    form_trigger_id, submission_key, payload_json, status,
                    attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, submitted_at
                ) VALUES (?, ?, ?, 'CLAIMED', 0, 5, NOW(), 'crashed-http-worker', NOW() - INTERVAL '10 seconds', ?)
                """,
                triggerId,
                "crash-sub-001",
                "{\"email\":\"recover@orynx.io\"}",
                System.currentTimeMillis()
        );

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();

        int recovered = submissionDispatcher.pollAndDispatchOnce("recovery-worker-1");
        assertThat(recovered).isEqualTo(1);
        assertThat(submissionDispatcher.pollAndDispatchOnce("recovery-worker-2")).isZero();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, execution_id, locked_by FROM form_submissions WHERE form_trigger_id = ? AND submission_key = ?",
                triggerId,
                "crash-sub-001"
        );
        assertThat(row.get("status")).isEqualTo("DISPATCHED");
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(1);
        assertThat(row.get("execution_id")).isNotNull();
        assertThat(row.get("locked_by")).isNull();

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        JsonNode inputJson = objectMapper.readTree(executions.get(0).getInputJson());
        assertThat(inputJson.get("form").get("email").asText()).isEqualTo("recover@orynx.io");
        assertThat(countOutboxRequests(wf.getId())).isEqualTo(1L);
    }

    @Test
    void concurrentSameKeySubmissionsCreateOnlyOneExecutionAndOutboxEvent() throws Exception {
        long userId = 504L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Concurrent Form WF");
        long triggerId = registerSimpleFormTrigger(jwt, wf.getId(), "concurrent-form");

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    MvcResult res = mockMvc.perform(post("/api/v1/forms/submit/concurrent-form")
                                    .header("Idempotency-Key", "concurrent-sub-001")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"email\":\"burst@orynx.io\"}"))
                            .andReturn();
                    return res.getResponse().getStatus();
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(15, TimeUnit.SECONDS));
            }
            assertThat(statuses).containsOnly(202, 200);
            assertThat(statuses.stream().filter(s -> s == 202).count()).isEqualTo(1L);
            assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(4L);
        } finally {
            pool.shutdownNow();
        }

        Long submissionCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM form_submissions WHERE form_trigger_id = ? AND submission_key = ?",
                Long.class,
                triggerId,
                "concurrent-sub-001"
        );
        assertThat(submissionCount).isEqualTo(1L);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
        assertThat(countOutboxRequests(wf.getId())).isEqualTo(1L);
    }

    @Test
    void retryExhaustionAndTerminalFailureRejectsSameKeyReplayWithConflict() throws Exception {
        long userId = 505L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Retry Exhaust Form WF");
        wf.setMaxConcurrentExecutions(1);
        workflowRepository.save(wf);
        long triggerId = registerSimpleFormTrigger(jwt, wf.getId(), "retry-exhaust-form");

        // Occupy the single concurrency slot so form submission hits transient failure -> RETRY_WAIT
        workflowService.startExecution(wf.getId(), new StartWorkflowExecutionRequest(), userId);

        mockMvc.perform(post("/api/v1/forms/submit/retry-exhaust-form")
                        .header("Idempotency-Key", "retry-sub-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"retry@orynx.io\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RETRY_WAIT"))
                .andExpect(jsonPath("$.duplicate").value(false));

        jdbcTemplate.update(
                "UPDATE form_submissions SET max_attempts = 2, next_attempt_at = NOW() - INTERVAL '1 second' WHERE form_trigger_id = ? AND submission_key = ?",
                triggerId,
                "retry-sub-001"
        );

        // Second attempt exhausts max_attempts=2 -> terminal FAILED
        assertThat(submissionDispatcher.pollAndDispatchOnce("retry-worker-1")).isZero();
        Map<String, Object> failedRow = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, failure_reason FROM form_submissions WHERE form_trigger_id = ? AND submission_key = ?",
                triggerId,
                "retry-sub-001"
        );
        assertThat(failedRow.get("status")).isEqualTo("FAILED");
        assertThat(((Number) failedRow.get("attempt_count")).intValue()).isEqualTo(2);
        assertThat((String) failedRow.get("failure_reason")).contains("maxConcurrentExecutions");

        // Replaying terminal FAILED submission returns 409 Conflict
        mockMvc.perform(post("/api/v1/forms/submit/retry-exhaust-form")
                        .header("Idempotency-Key", "retry-sub-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"retry@orynx.io\"}"))
                .andExpect(status().isConflict());

        // Repeated expired-lease crashes also exhaust max_attempts to FAILED via claimBatch
        jdbcTemplate.update(
                """
                INSERT INTO form_submissions (
                    form_trigger_id, submission_key, payload_json, status,
                    attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, submitted_at
                ) VALUES (?, ?, ?, 'CLAIMED', 1, 2, NOW(), 'dead-worker', NOW() - INTERVAL '10 seconds', ?)
                """,
                triggerId,
                "crash-exhaust-001",
                "{\"email\":\"poison@orynx.io\"}",
                System.currentTimeMillis()
        );
        assertThat(submissionStore.claimBatch("reaper-worker", 10, 30L)).isEmpty();
        Map<String, Object> exhaustedRow = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, locked_by FROM form_submissions WHERE form_trigger_id = ? AND submission_key = ?",
                triggerId,
                "crash-exhaust-001"
        );
        assertThat(exhaustedRow.get("status")).isEqualTo("FAILED");
        assertThat(((Number) exhaustedRow.get("attempt_count")).intValue()).isEqualTo(2);
        assertThat(exhaustedRow.get("locked_by")).isNull();
    }

    @Test
    void crashAfterExecutionCommitBeforeMarkDispatchedRecoversWithoutDuplicates() throws Exception {
        long userId = 506L;
        String jwt = mintJwt(userId);
        Workflow wf = createSampleWorkflow(userId, "Crash After Start Form WF");
        long triggerId = registerSimpleFormTrigger(jwt, wf.getId(), "crash-after-start-form");
        String submissionKey = "crash-after-start-001";

        jdbcTemplate.update(
                """
                INSERT INTO form_submissions (
                    form_trigger_id, submission_key, payload_json, status,
                    attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, submitted_at
                ) VALUES (?, ?, ?, 'CLAIMED', 0, 5, NOW(), 'crashed-after-start-worker', NOW() - INTERVAL '10 seconds', ?)
                """,
                triggerId,
                submissionKey,
                "{\"email\":\"after-start@orynx.io\"}",
                System.currentTimeMillis()
        );

        StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
        startReq.setInput(Map.of(
                "_trigger", Map.of("source", "FORM_SUBMISSION", "formKey", "crash-after-start-form", "submissionKey", submissionKey),
                "form", Map.of("email", "after-start@orynx.io")
        ));
        WorkflowExecutionResponse originalExecution = workflowService.startExecution(
                wf.getId(),
                startReq,
                userId,
                false,
                "form:" + triggerId + ":" + submissionKey
        );

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
        assertThat(countOutboxRequests(wf.getId())).isEqualTo(1L);

        int recovered = submissionDispatcher.pollAndDispatchOnce("recovery-after-start-worker");
        assertThat(recovered).isEqualTo(1);
        assertThat(submissionDispatcher.pollAndDispatchOnce("recovery-after-start-worker-2")).isZero();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, execution_id, locked_by FROM form_submissions WHERE form_trigger_id = ? AND submission_key = ?",
                triggerId,
                submissionKey
        );
        assertThat(row.get("status")).isEqualTo("DISPATCHED");
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("execution_id")).longValue()).isEqualTo(originalExecution.getId());
        assertThat(row.get("locked_by")).isNull();

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
        assertThat(countOutboxRequests(wf.getId())).isEqualTo(1L);
    }

    @Test
    void updateFormTriggerPersistsChangesAndPreservesSubmissions() throws Exception {
        long user1 = 601L;
        long user2 = 602L;
        String user1Jwt = mintJwt(user1);
        String user2Jwt = mintJwt(user2);

        Workflow wf1 = createSampleWorkflow(user1, "Update Form WF");

        // Create form trigger
        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "update-form-test",
                  "name": "Original Form",
                  "description": "Original description",
                  "fields": [
                    {"name": "email", "label": "Email", "type": "email", "required": true}
                  ]
                }
                """.formatted(wf1.getId());

        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // Submit a form to create submission history
        mockMvc.perform(post("/api/v1/forms/submit/update-form-test")
                        .header("Idempotency-Key", "sub-before-update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"before@update.io\"}"))
                .andExpect(status().isAccepted());

        // Update name, description, and fields
        String updateBody = """
                {
                  "name": "Updated Form",
                  "description": "Updated description",
                  "fields": [
                    {"name": "email", "label": "Email", "type": "email", "required": true},
                    {"name": "company", "label": "Company", "type": "text", "required": false}
                  ]
                }
                """;

        MvcResult updateRes = mockMvc.perform(put("/api/v1/forms/triggers/" + triggerId)
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode updated = objectMapper.readTree(updateRes.getResponse().getContentAsString());

        assertThat(updated.get("name").asText()).isEqualTo("Updated Form");
        assertThat(updated.get("description").asText()).isEqualTo("Updated description");
        assertThat(updated.get("fields").size()).isEqualTo(2);
        assertThat(updated.get("fields").get(1).get("name").asText()).isEqualTo("company");

        // Cross-owner update returns 404
        mockMvc.perform(put("/api/v1/forms/triggers/" + triggerId)
                        .header("Authorization", user2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isNotFound());

        // Invalid fields schema returns 400
        String invalidFieldsBody = """
                {
                  "fields": [
                    {"name": "email", "label": "Email", "type": "email", "required": true},
                    {"name": "invalid-field!", "label": "Invalid", "type": "text", "required": false}
                  ]
                }
                """;
        mockMvc.perform(put("/api/v1/forms/triggers/" + triggerId)
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidFieldsBody))
                .andExpect(status().isBadRequest());

        // Submissions preserved
        MvcResult submissionsRes = mockMvc.perform(get("/api/v1/forms/triggers/" + triggerId + "/submissions")
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode submissions = objectMapper.readTree(submissionsRes.getResponse().getContentAsString());
        assertThat(submissions.get("content").size()).isEqualTo(1);
        assertThat(submissions.get("content").get(0).get("submissionKey").asText()).isEqualTo("sub-before-update");

        // Submit valid payload under new fields schema
        mockMvc.perform(post("/api/v1/forms/submit/update-form-test")
                        .header("Idempotency-Key", "sub-after-update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"after@update.io\",\"company\":\"Acme Inc\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"));

        // Verify both submissions exist
        MvcResult submissionsAfter = mockMvc.perform(get("/api/v1/forms/triggers/" + triggerId + "/submissions")
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode submissionsAfterJson = objectMapper.readTree(submissionsAfter.getResponse().getContentAsString());
        assertThat(submissionsAfterJson.get("content").size()).isEqualTo(2);
    }
}
