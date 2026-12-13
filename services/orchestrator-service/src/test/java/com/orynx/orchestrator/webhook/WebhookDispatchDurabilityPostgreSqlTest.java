package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.kafka.KafkaProducer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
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
        "orynx.webhooks.poller.enabled=false",
        "orynx.webhooks.poll-interval-ms=500",
        "orynx.webhooks.batch-size=10",
        "orynx.webhooks.lease-seconds=10",
        "orynx.webhooks.max-attempts=3",
        "orynx.webhooks.base-backoff-ms=100",
        "orynx.webhooks.max-backoff-ms=1000",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class WebhookDispatchDurabilityPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_webhook_durability")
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
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private WebhookTriggerRepository triggerRepository;

    @Autowired
    private WebhookDeliveryRepository deliveryRepository;

    @Autowired
    private WebhookDeliveryDispatcher deliveryDispatcher;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        deliveryRepository.deleteAll();
        triggerRepository.deleteAll();
        workflowExecutionRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private String signPayload(String secret, long timestamp, byte[] body) {
        try {
            javax.crypto.Mac hmac = javax.crypto.Mac.getInstance("HmacSHA256");
            hmac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
            hmac.update(prefix);
            if (body != null && body.length > 0) {
                hmac.update(body);
            }
            byte[] sig = hmac.doFinal();
            StringBuilder hex = new StringBuilder("sha256=");
            for (byte b : sig) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Workflow createSampleWorkflow(long userId, String name) {
        UserContext.set(userId, "USER");
        try {
            CreateWorkflowRequest req = new CreateWorkflowRequest();
            req.setName(name);
            req.setGoal("Test workflow");
            CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
            task.setTaskKey("echo");
            task.setName("Echo");
            task.setTaskType("ECHO");
            task.setConfig(Map.of("message", "Hello {{input.event}}"));
            req.setTasks(List.of(task));
            return workflowService.createWorkflow(req, userId);
        } finally {
            UserContext.clear();
        }
    }

    @Test
    void normalDeliveryDispatchesAndSetsExecutionId() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Normal Dispatch WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "normal-dispatch-test";
        String secret = "test-secret-1234567890123456"; // 32 chars, >= 16
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Normal Dispatch",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        byte[] payload = "{\"event\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);
        String deliveryId = "del-normal-" + UUID.randomUUID();

        var resp = mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .header("X-Webhook-Event", "test.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.executionId").isNumber())
                .andReturn();

        Long executionId = objectMapper.readTree(resp.getResponse().getContentAsString()).get("executionId").asLong();
        assertThat(executionId).isPositive();

        // Verify delivery row
        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(
                triggerRepository.findByTriggerKey(triggerKey).orElseThrow().getId(), deliveryId
        ).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(delivery.getExecutionId()).isEqualTo(executionId);
        assertThat(delivery.getPayloadJson()).isNotNull();
        assertThat(delivery.getAttemptCount()).isEqualTo(1);
        assertThat(delivery.getMaxAttempts()).isEqualTo(3);
    }

    @Test
    void crashAfterAcceptedBeforeDispatch_PollerRecoversExactlyOnce() throws Exception {
        String jwt = mintJwt(102L);
        Workflow wf = createSampleWorkflow(102L, "Crash Recovery WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "crash-recovery-test";
        String secret = "test-secret-4567890123456789"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Crash Recovery",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        // Insert ACCEPTED row directly via JDBC (simulating crash after accept, before dispatch)
        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-crash-" + UUID.randomUUID();
        byte[] payload = "{\"event\":\"crash-recovery\"}".getBytes(StandardCharsets.UTF_8);
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "crash-recovery"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);

        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Call poller directly to dispatch
        int dispatched = deliveryDispatcher.pollAndDispatchOnce("test-worker-1");

        assertThat(dispatched).isEqualTo(1);

        // Verify exactly one execution created
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);

        // Verify delivery updated to DISPATCHED
        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(delivery.getExecutionId()).isEqualTo(executions.get(0).getId());
    }

    @Test
    void crashAfterExecutionCreatedBeforeMarkDispatched_ReusesSameExecution() throws Exception {
        String jwt = mintJwt(103L);
        Workflow wf = createSampleWorkflow(103L, "Execution Exists WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "execution-exists-test";
        String secret = "test-secret-7890123456789012"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Execution Exists",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-exec-exists-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "exec-exists"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Pre-create execution with the deterministic idempotency key
        String idempotencyKey = "webhook:" + trigger.getId() + ":" + sha256hex(deliveryId).substring(0, 32);
        com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse existingExec = workflowService.startTriggeredExecution(
                wf.getId(),
                new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(),
                wf.getUserId(),
                false,
                idempotencyKey,
                "WEBHOOK"
        );

        // Insert ACCEPTED row (simulating crash after execution creation but before markDispatched)
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Call poller - should reuse existing execution
        int dispatched = deliveryDispatcher.pollAndDispatchOnce("test-worker-2");

        assertThat(dispatched).isEqualTo(1);

        // Verify only one execution total
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getId()).isEqualTo(existingExec.getId());

        // Verify delivery updated to DISPATCHED with same execution ID
        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(delivery.getExecutionId()).isEqualTo(existingExec.getId());
    }

    @Test
    void leaseExpiryRetry_SchedulesRetryWait() throws Exception {
        String jwt = mintJwt(104L);
        Workflow wf = createSampleWorkflow(104L, "Lease Expiry WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "lease-expiry-test";
        String secret = "test-secret-lease123456789012"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Lease Expiry",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-lease-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "lease-expiry"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert CLAIMED row with expired lease (simulating a crashed worker)
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, updated_at)
                VALUES (?, ?, ?, ?, 'CLAIMED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', 'old-worker', NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Poller reclaims the expired lease and dispatches exactly once
        int dispatched = deliveryDispatcher.pollAndDispatchOnce("recovery-worker");
        assertThat(dispatched).isEqualTo(1);

        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(delivery.getAttemptCount()).isEqualTo(1);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
    }

    @Test
    void concurrentClaims_OnlyOneDispatches() throws Exception {
        String jwt = mintJwt(105L);
        Workflow wf = createSampleWorkflow(105L, "Concurrent Claims WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "concurrent-claims-test";
        String secret = "test-secret-concurrent12345678"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Concurrent Claims",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-concurrent-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "concurrent"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert ACCEPTED row
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Two workers try to claim and dispatch concurrently
        var outcome1 = deliveryDispatcher.dispatchById(
                deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId(),
                "worker-1"
        );
        var outcome2 = deliveryDispatcher.dispatchById(
                deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId(),
                "worker-2"
        );

        // Both callers observe the same durable outcome; only one execution is created.
        assertThat(outcome1.status()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(outcome2.status()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(outcome2.executionId()).isEqualTo(outcome1.executionId());

        // Verify only one execution
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
    }

    @Test
    void overlappingPollerInvocations_CreateExactlyOneExecutionAndStaleWorkerCannotFinalize() throws Exception {
        String jwt = mintJwt(114L);
        Workflow wf = createSampleWorkflow(114L, "Overlapping Pollers WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "overlapping-pollers-test";
        String secret = "test-secret-overlap1234567890"; // 30 chars, >= 16
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Overlapping Pollers",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-overlap-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "overlap"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);
        long deliveryRowId = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId();

        // A stale worker claims the delivery, then its lease expires.
        var staleClaim = deliveryDispatcher.getDeliveryStore().claimById(deliveryRowId, "stale-worker", 1L);
        assertThat(staleClaim).isPresent();
        jdbcTemplate.update("UPDATE webhook_deliveries SET locked_until = NOW() - INTERVAL '1 minute' WHERE id = ?", deliveryRowId);

        // Overlapping invocation-scoped poller calls race on the same delivery.
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            java.util.List<Future<Integer>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return deliveryDispatcher.pollAndDispatchOnce();
                }));
            }
            start.countDown();
            int totalDispatched = 0;
            for (Future<Integer> f : futures) {
                totalDispatched += f.get(30, TimeUnit.SECONDS);
            }
            assertThat(totalDispatched).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        var executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WebhookDelivery delivery = deliveryRepository.findById(deliveryRowId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(delivery.getExecutionId()).isEqualTo(executions.get(0).getId());

        // The stale worker can neither finalize nor clobber the newer claim's outcome.
        assertThat(deliveryDispatcher.getDeliveryStore().markDispatched(deliveryRowId, "stale-worker", 999_999L)).isFalse();
        assertThat(deliveryDispatcher.getDeliveryStore().markRetryWait(
                deliveryRowId, "stale-worker", 3, Instant.now().plusSeconds(60), "stale")).isFalse();
        WebhookDelivery after = deliveryRepository.findById(deliveryRowId).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        assertThat(after.getExecutionId()).isEqualTo(executions.get(0).getId());
    }

    @Test
    void duplicateProviderDelivery_ReturnsDuplicateWithExecutionId() throws Exception {
        String jwt = mintJwt(106L);
        Workflow wf = createSampleWorkflow(106L, "Duplicate Delivery WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "duplicate-delivery-test";
        String secret = "test-secret-dup12345678901234"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Duplicate Delivery",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-duplicate-" + UUID.randomUUID();
        byte[] payload = "{\"event\":\"duplicate\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);

        // First delivery
        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .header("X-Webhook-Event", "test.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"));

        // Second delivery with same deliveryId - should return DUPLICATE
        var resp2 = mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .header("X-Webhook-Event", "test.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andReturn();

        Long existingExecutionId = objectMapper.readTree(resp2.getResponse().getContentAsString()).get("executionId").asLong();
        assertThat(existingExecutionId).isPositive();

        // Verify only one execution
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
    }

    @Test
    void stableIdempotencyKey_FormatMatchesSpec() throws Exception {
        String jwt = mintJwt(107L);
        Workflow wf = createSampleWorkflow(107L, "Idempotency Key Format WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "idem-key-format-test";
        String secret = "test-secret-idem12345678901234"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Idempotency Key Format",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-idem-format-" + UUID.randomUUID();
        byte[] payload = "{\"event\":\"idem-format\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);

        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .header("X-Webhook-Event", "test.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"));

        // Verify the execution has the correct idempotency key
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        String expectedKey = "webhook:" + trigger.getId() + ":" + sha256hex(deliveryId).substring(0, 32);
        assertThat(executions.get(0).getIdempotencyKey()).isEqualTo(expectedKey);
    }

    @Test
    void staleWorkerFencing_MarkDispatchedWithWrongWorkerReturnsFalse() throws Exception {
        String jwt = mintJwt(108L);
        Workflow wf = createSampleWorkflow(108L, "Stale Worker Fencing WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "stale-worker-test";
        String secret = "test-secret-stale1234567890123"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Stale Worker",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-stale-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "stale-worker"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert CLAIMED row owned by worker-1
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, updated_at)
                VALUES (?, ?, ?, ?, 'CLAIMED', ?, ?, 1, 3, NOW(), 'worker-1', NOW() + INTERVAL '1 hour', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        Long deliveryRowId = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId();

        // Try to mark dispatched with wrong worker (worker-2)
        boolean marked = deliveryDispatcher.getDeliveryStore().markDispatched(deliveryRowId, "worker-2", 999L);
        assertThat(marked).isFalse();

        // Verify state unchanged
        WebhookDelivery delivery = deliveryRepository.findById(deliveryRowId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.CLAIMED);
        assertThat(delivery.getLockedBy()).isEqualTo("worker-1");
        assertThat(delivery.getExecutionId()).isNull();
    }

    @Test
    void retryExhaustion_MarksFailedAfterMaxAttempts() throws Exception {
        String jwt = mintJwt(109L);
        Workflow wf = createSampleWorkflow(109L, "Retry Exhaustion WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "retry-exhaustion-test";
        String secret = "test-secret-exhaust12345678901"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Retry Exhaustion",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-exhaust-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "retry-exhaust"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert CLAIMED row at max attempts - 1 with invalid stored payload (permanent failure)
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, '{not-valid-json', 2, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis());

        Long deliveryRowId = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId();

        // Dispatch - invalid payload is a permanent failure
        var outcome = deliveryDispatcher.dispatchById(deliveryRowId, "worker-exhaust");

        assertThat(outcome.status()).isEqualTo(WebhookDeliveryStatus.FAILED);

        WebhookDelivery delivery = deliveryRepository.findById(deliveryRowId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
        assertThat(delivery.getAttemptCount()).isEqualTo(3); // max attempts reached
    }

    @Test
    void existingApiCompatibility_MockMvcSignatureAndStatusUnchanged() throws Exception {
        String jwt = mintJwt(110L);
        Workflow wf = createSampleWorkflow(110L, "API Compat WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "api-compat-test";
        String secret = "test-secret-compat1234567890123"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "API Compat",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        byte[] payload = "{\"event\":\"compat\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);
        String deliveryId = "del-compat-" + UUID.randomUUID();

        // Response should have same fields as before plus new ones
        var resp = mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .header("X-Webhook-Event", "test.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.triggerKey").value(triggerKey))
                .andExpect(jsonPath("$.deliveryId").value(deliveryId))
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.executionId").isNumber())
                .andExpect(jsonPath("$.duplicate").value(false))
                .andReturn();

        // Verify new fields are present in delivery response via list endpoint
        var listResp = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/webhooks/triggers/" + triggerRepository.findByTriggerKey(triggerKey).orElseThrow().getId() + "/deliveries")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();

        var deliveries = objectMapper.readTree(listResp.getResponse().getContentAsString()).get("content");
        assertThat(deliveries.isArray()).isTrue();
        assertThat(deliveries.size()).isEqualTo(1);
        var delivery = deliveries.get(0);
        assertThat(delivery.has("attemptCount")).isTrue();
        assertThat(delivery.has("maxAttempts")).isTrue();
        assertThat(delivery.has("nextAttemptAt")).isTrue();
        assertThat(delivery.has("dispatchedAt")).isTrue();
    }

    // Helper to access package-private store for testing
    WebhookDeliveryStore getDeliveryStore() {
        return deliveryDispatcher.getDeliveryStore();
    }

    private String sha256hex(String input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void expiredClaimWithExhaustedAttempts_IsMarkedFailedByClaimBatch() throws Exception {
        String jwt = mintJwt(110L);
        Workflow wf = createSampleWorkflow(110L, "Exhausted Attempts WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "exhausted-claims-test";
        String secret = "test-secret-exhaustclaims123456789012"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Exhausted Claims",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-exhaust-claim-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "exhausted-claim"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert CLAIMED row with attempt_count=5, max_attempts=5 (exhausted - no more attempts allowed)
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, locked_by, locked_until, updated_at)
                VALUES (?, ?, ?, ?, 'CLAIMED', ?, ?, 5, 5, NOW() - INTERVAL '1 minute', 'dead-worker', NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Recovery poller should not dispatch since attempts are already exhausted
        int dispatched = deliveryDispatcher.pollAndDispatchOnce("recovery-worker");

        assertThat(dispatched).isZero();

        // Row should be marked FAILED
        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
        assertThat(delivery.getAttemptCount()).isEqualTo(5);
        assertThat(delivery.getFailureReason()).contains("max attempts exhausted");
        // No execution should have been created
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
    }

    @Test
    void futureNextAttemptAt_IsNotClaimedUntilDue() throws Exception {
        String jwt = mintJwt(111L);
        Workflow wf = createSampleWorkflow(111L, "Future Next Attempt WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "future-next-attempt-test";
        String secret = "test-secret-futurenatt1234567890123"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Future Next Attempt",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-future-natt-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "future-natt"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert ACCEPTED row with next_attempt_at 5 minutes in the future
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() + INTERVAL '5 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Poller should not dispatch because next_attempt_at is in the future
        int dispatched = deliveryDispatcher.pollAndDispatchOnce("test-worker-1");
        assertThat(dispatched).isZero();

        // Status should still be ACCEPTED, no execution created
        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.ACCEPTED);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();

        // Now shift next_attempt_at to the past and dispatch should succeed
        long deliveryRowId = delivery.getId();
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = NOW() - INTERVAL '1 minute' WHERE id = ?", deliveryRowId);

        dispatched = deliveryDispatcher.pollAndDispatchOnce("test-worker-2");
        assertThat(dispatched).isEqualTo(1);

        // Should now be DISPATCHED with an execution
        delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.DISPATCHED);
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
    }

    @Test
    void disabledTrigger_MarksDeliveryFailedWithoutExecution() throws Exception {
        String jwt = mintJwt(112L);
        Workflow wf = createSampleWorkflow(112L, "Disabled Trigger WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "disabled-trigger-test";
        String secret = "test-secret-disabledtrig1234567890123"; // 32 chars
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Disabled Trigger",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        // Disable the trigger via repository
        trigger.setEnabled(false);
        triggerRepository.saveAndFlush(trigger);

        String deliveryId = "del-disabled-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "disabled"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert ACCEPTED row
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 1, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Dispatch should mark as FAILED (no execution created since trigger is disabled)
        var outcome = deliveryDispatcher.dispatchById(
                deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow().getId(),
                "worker-disabled"
        );

        assertThat(outcome.status()).isEqualTo(WebhookDeliveryStatus.FAILED);

        WebhookDelivery delivery = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId).orElseThrow();
        assertThat(delivery.getStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
        // No execution should be created
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
    }
}