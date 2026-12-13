package com.orynx.orchestrator.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.form.FormSubmissionDispatcher;
import com.orynx.orchestrator.form.FormTrigger;
import com.orynx.orchestrator.form.FormTriggerRepository;
import com.orynx.orchestrator.schedule.DurableScheduleDispatcher;
import com.orynx.orchestrator.schedule.WorkflowSchedule;
import com.orynx.orchestrator.schedule.WorkflowScheduleRepository;
import com.orynx.orchestrator.webhook.WebhookDeliveryDispatcher;
import com.orynx.orchestrator.webhook.WebhookTrigger;
import com.orynx.orchestrator.webhook.WebhookTriggerRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.chain.WorkflowChainDispatcher;
import com.orynx.orchestrator.chain.WorkflowChainDispatch;
import com.orynx.orchestrator.chain.WorkflowChainDispatchStatus;
import com.orynx.orchestrator.chain.WorkflowChainStore;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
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
        "orynx.forms.poller.enabled=false",
        "orynx.chain.poller.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class TriggerProvenancePostgreSqlTest {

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
            .withDatabaseName("orynx_orch_trigger_provenance")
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
    private WebhookTriggerRepository webhookTriggerRepository;

    @Autowired
    private WebhookDeliveryDispatcher webhookDispatcher;

    @Autowired
    private FormTriggerRepository formTriggerRepository;

    @Autowired
    private FormSubmissionDispatcher formDispatcher;

    @Autowired
    private WorkflowScheduleRepository scheduleRepository;

    @Autowired
    private DurableScheduleDispatcher scheduleDispatcher;

    @Autowired
    private WorkflowChainDispatcher chainDispatcher;

    @Autowired
    private WorkflowChainStore chainStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        workflowExecutionRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowRepository.deleteAll();
        webhookTriggerRepository.deleteAll();
        formTriggerRepository.deleteAll();
        scheduleRepository.deleteAll();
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
            task.setConfig(Map.of("message", "Hello"));
            req.setTasks(List.of(task));
            return workflowService.createWorkflow(req, userId);
        } finally {
            UserContext.clear();
        }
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

    @Test
    void manualExecution_HasTriggerSourceMANUAL() {
        String jwt = mintJwt(301L);
        Workflow wf = createSampleWorkflow(301L, "Manual Trigger WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Use controller endpoint
        var request = new StartWorkflowExecutionRequest();
        request.setInput(Map.of("test", "manual"));
        String idempotencyKey = "manual-test-" + UUID.randomUUID();

        WorkflowExecutionResponse resp = workflowService.startTriggeredExecution(
                wf.getId(), request, wf.getUserId(), false, idempotencyKey, "MANUAL");

        // Verify execution has trigger_source = MANUAL
        WorkflowExecution exec = workflowExecutionRepository.findById(resp.getId()).orElseThrow();
        assertThat(exec.getTriggerSource()).isEqualTo("MANUAL");
        assertThat(exec.getIdempotencyKey()).isEqualTo(idempotencyKey);
        assertThat(exec.getChainDepth()).isEqualTo(0);
    }

    @Test
    void scheduleExecution_HasTriggerSourceSCHEDULE_AndTriggerMetadata() throws Exception {
        String jwt = mintJwt(302L);
        Workflow wf = createSampleWorkflow(302L, "Schedule Trigger WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        int processed = scheduleDispatcher.pollAndDispatchDueSchedules(fireAt, "test-instance");

        assertThat(processed).isEqualTo(1);

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("SCHEDULE");
        assertThat(exec.getIdempotencyKey()).isEqualTo("schedule:" + schedule.getId() + ":" + fireAt);

        // Verify _trigger metadata in input
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"SCHEDULE\"");
        assertThat(inputJson).contains("\"triggerId\":" + schedule.getId());
        assertThat(inputJson).contains("\"externalId\":\"" + fireAt + "\"");
    }

    @Test
    void webhookExecution_HasTriggerSourceWEBHOOK_AndTriggerMetadata() throws Exception {
        String jwt = mintJwt(303L);
        Workflow wf = createSampleWorkflow(303L, "Webhook Trigger WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "provenance-webhook";
        String secret = "prov-secret-0123456789abcdef";
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Provenance Webhook",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = webhookTriggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-provenance-" + UUID.randomUUID();
        byte[] payload = "{\"event\":\"provenance\"}".getBytes(StandardCharsets.UTF_8);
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

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("WEBHOOK");
        assertThat(exec.getIdempotencyKey()).isEqualTo("webhook:" + trigger.getId() + ":" + sha256hex(deliveryId).substring(0, 32));

        // Verify _trigger metadata in input
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"WEBHOOK\"");
        assertThat(inputJson).contains("\"triggerId\":" + trigger.getId());
        assertThat(inputJson).contains("\"externalId\":\"" + deliveryId + "\"");
    }

    @Test
    void formSubmissionExecution_HasTriggerSourceFORM_SUBMISSION_AndTriggerMetadata() throws Exception {
        String jwt = mintJwt(304L);
        Workflow wf = createSampleWorkflow(304L, "Form Trigger WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Create form trigger
        var formResp = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "formKey", "provenance-form",
                                "name", "Provenance Form",
                                "description", "Test form",
                                "fields", List.of(
                                        Map.of("name", "name", "type", "text", "label", "Name", "required", true)
                                )
                        ))))
                .andExpect(status().isCreated())
                .andReturn();

        FormTrigger formTrigger = formTriggerRepository.findByFormKey("provenance-form").orElseThrow();
        String submissionKey = "sub-" + UUID.randomUUID();

        // Submit form
        mockMvc.perform(post("/api/v1/forms/submit/provenance-form")
                        .header("Idempotency-Key", submissionKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "Test User"))))
                .andExpect(status().isAccepted());

        // Form submission is dispatched synchronously during submit; poller has nothing left to claim.
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("FORM_SUBMISSION");
        assertThat(exec.getIdempotencyKey()).isEqualTo("form:" + formTrigger.getId() + ":" + submissionKey);

        // Verify _trigger metadata in input (includes form payload)
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"FORM_SUBMISSION\"");
        assertThat(inputJson).contains("\"triggerId\":" + formTrigger.getId());
        assertThat(inputJson).contains("\"externalId\":\"" + submissionKey + "\"");
        assertThat(inputJson).contains("\"form\"");
        assertThat(inputJson).contains("\"name\":\"Test User\"");
    }

    @Test
    void workflowChainExecution_HasTriggerSourceWORKFLOW_CHAIN_AndTriggerMetadata() {
        String jwt = mintJwt(305L);
        Workflow parent = createSampleWorkflow(305L, "Parent Chain WF");
        parent.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(parent);

        Workflow child = createSampleWorkflow(305L, "Child Chain WF");
        child.setMaxConcurrentExecutions(10);
        child.setDependsOnWorkflow(parent);
        child.setAutoTriggerOnDependency(true);
        workflowRepository.saveAndFlush(child);

        // Create parent execution
        WorkflowExecution parentExec = WorkflowExecution.builder()
                .workflow(parent)
                .status(WorkflowStatus.COMPLETED)
                .startedAt(System.currentTimeMillis() - 1000)
                .completedAt(System.currentTimeMillis())
                .executionGeneration(1L)
                .versionNumber(1)
                .inputJson("{}")
                .userId(parent.getUserId())
                .chainDepth(0)
                .build();
        parentExec = workflowExecutionRepository.saveAndFlush(parentExec);

        // Enqueue chain dispatch
        chainDispatcher.enqueueForCompletedParent(parent, parentExec);

        // Poll chain dispatcher
        int dispatched = chainDispatcher.pollAndDispatchOnce("chain-worker-test");

        assertThat(dispatched).isEqualTo(1);

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(exec.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(exec.getChainDepth()).isEqualTo(1);

        // Verify _trigger metadata in input
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"WORKFLOW_CHAIN\"");
        assertThat(inputJson).contains("\"parentWorkflowId\":" + parent.getId());
        assertThat(inputJson).contains("\"parentExecutionId\":" + parentExec.getId());
    }

    @Test
    void recoveredScheduleDispatch_RetainsProvenance() throws Exception {
        String jwt = mintJwt(306L);
        Workflow wf = createSampleWorkflow(306L, "Recovered Schedule Provenance WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with expired lease
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        // Recovery
        int recovered = scheduleDispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("SCHEDULE");
        assertThat(exec.getIdempotencyKey()).isEqualTo("schedule:" + schedule.getId() + ":" + fireAt);

        // Verify _trigger metadata preserved
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"SCHEDULE\"");
        assertThat(inputJson).contains("\"triggerId\":" + schedule.getId());
        assertThat(inputJson).contains("\"externalId\":\"" + fireAt + "\"");
    }

    @Test
    void recoveredWebhookDispatch_RetainsProvenance() throws Exception {
        String jwt = mintJwt(307L);
        Workflow wf = createSampleWorkflow(307L, "Recovered Webhook Provenance WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "recovered-provenance-webhook";
        String secret = "recovered-secret-0123456789abcdef";
        var triggerResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Recovered Provenance Webhook",
                                "eventType", "test.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String returnedSecret = objectMapper.readTree(triggerResp.getResponse().getContentAsString()).get("signingSecret").asText();

        WebhookTrigger trigger = webhookTriggerRepository.findByTriggerKey(triggerKey).orElseThrow();
        String deliveryId = "del-recovered-prov-" + UUID.randomUUID();
        String payloadJson = objectMapper.writeValueAsString(Map.of("event", "recovered-provenance"));
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payloadJson.getBytes(StandardCharsets.UTF_8));

        // Insert ACCEPTED row (simulating crash after accept)
        jdbcTemplate.update("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, received_at, payload_json, attempt_count, max_attempts, next_attempt_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACCEPTED', ?, ?, 0, 3, NOW() - INTERVAL '1 minute', NOW())
                """, trigger.getId(), deliveryId, "test.event", ts, System.currentTimeMillis(), payloadJson);

        // Poll webhook dispatcher
        int dispatched = webhookDispatcher.pollAndDispatchOnce("recovery-webhook-worker");

        assertThat(dispatched).isEqualTo(1);

        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        WorkflowExecution exec = executions.get(0);
        assertThat(exec.getTriggerSource()).isEqualTo("WEBHOOK");
        assertThat(exec.getIdempotencyKey()).isEqualTo("webhook:" + trigger.getId() + ":" + sha256hex(deliveryId).substring(0, 32));

        // Verify _trigger metadata preserved
        String inputJson = exec.getInputJson();
        assertThat(inputJson).contains("\"source\":\"WEBHOOK\"");
        assertThat(inputJson).contains("\"triggerId\":" + trigger.getId());
        assertThat(inputJson).contains("\"externalId\":\"" + deliveryId + "\"");
    }

    private WorkflowSchedule createSchedule(String jwt, Long workflowId, String cron, String timezone) throws Exception {
        var resp = mockMvc.perform(post("/api/v1/schedules")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", workflowId,
                                "name", "Test Schedule",
                                "cronExpression", cron,
                                "timezone", timezone,
                                "versionPolicy", "CURRENT_VERSION_AT_FIRE_TIME",
                                "missedFirePolicy", "SKIP",
                                "concurrencyPolicy", "ALLOW"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long scheduleId = objectMapper.readTree(resp.getResponse().getContentAsString()).get("id").asLong();
        return scheduleRepository.findById(scheduleId).orElseThrow();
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
}