package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
class WebhookTriggersPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_webhook_test")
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
    private WebhookDeliveryRepository webhookDeliveryRepository;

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

    @Test
    void webhookTriggerLifecycleIngressIdempotencyAndFailureTracking() throws Exception {
        String user1Jwt = mintJwt(101L);
        String user2Jwt = mintJwt(202L);

        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setConfig(Map.of("message", "{{input.event}}"));

        CreateWorkflowRequest wfReq = new CreateWorkflowRequest();
        wfReq.setName("Webhook Target WF");
        wfReq.setGoal("Handle webhook events");
        wfReq.setTasks(List.of(task));

        Workflow wf = workflowService.createWorkflow(wfReq, 101L);
        wf.setMaxConcurrentExecutions(1);
        wf = workflowRepository.saveAndFlush(wf);

        String createTriggerBody = objectMapper.writeValueAsString(Map.of(
                "workflowId", wf.getId(),
                "triggerKey", "github-push-hook",
                "name", "GitHub Push",
                "eventType", "github.push",
                "replayWindowSeconds", 300
        ));

        // Unauthenticated trigger creation -> 401
        mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createTriggerBody))
                .andExpect(status().isUnauthorized());

        // Cross-user IDOR on workflow -> 404
        mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", user2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createTriggerBody))
                .andExpect(status().isNotFound());

        // Owner creates trigger -> 201 with one-time signingSecret
        MvcResult createdRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createTriggerBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.triggerKey").value("github-push-hook"))
                .andExpect(jsonPath("$.signingSecret").isNotEmpty())
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(createdRes.getResponse().getContentAsString());
        long triggerId = createdJson.get("id").asLong();
        String secret = createdJson.get("signingSecret").asText();

        // Subsequent GET omits signingSecret; user2 gets 404
        mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.signingSecret").doesNotExist());

        mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", user2Jwt))
                .andExpect(status().isNotFound());

        long nowSec = Instant.now().getEpochSecond();
        byte[] validPayload = "{\"event\":\"push\",\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String validSig = "sha256=" + WebhookSecurityValidator.computeHmacSha256Hex(secret, nowSec, validPayload);

        // Invalid signature with wrong event type -> 401 (must NOT leak eventType mismatch before auth - S59-AUD-01)
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", "sha256=" + "0".repeat(64))
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0001")
                        .header("X-Webhook-Event", "wrong.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isUnauthorized());

        // Expired timestamp -> 401
        long expiredTs = nowSec - 600;
        String expiredSig = "sha256=" + WebhookSecurityValidator.computeHmacSha256Hex(secret, expiredTs, validPayload);
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", expiredSig)
                        .header("X-Webhook-Timestamp", String.valueOf(expiredTs))
                        .header("X-Webhook-Delivery", "deliv-0001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isUnauthorized());

        // Secret syntax in payload -> 400
        byte[] badPayload = "{\"event\":\"{{secret:API_KEY}}\"}".getBytes(StandardCharsets.UTF_8);
        String badPayloadSig = "sha256=" + WebhookSecurityValidator.computeHmacSha256Hex(secret, nowSec, badPayload);
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", badPayloadSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-bad-payload")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badPayload))
                .andExpect(status().isBadRequest());

        // Valid signed ingress -> 202 DISPATCHED
        MvcResult ingestRes = mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", validSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0001")
                        .header("X-Webhook-Event", "github.push")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.executionId").isNumber())
                .andReturn();

        long firstExecId = objectMapper.readTree(ingestRes.getResponse().getContentAsString())
                .get("executionId").asLong();

        // Duplicate delivery -> 200 DUPLICATE with same executionId and no second execution
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", validSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0001")
                        .header("X-Webhook-Event", "github.push")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.executionId").value(firstExecId));

        assertThat(workflowExecutionRepository.countByWorkflowIdAndStatusIn(
                wf.getId(), List.of(WorkflowStatus.RUNNING, WorkflowStatus.PAUSED))).isEqualTo(1L);

        // Second distinct delivery hits maxConcurrentExecutions=1 -> records FAILED delivery
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", validSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isBadRequest());

        WebhookDelivery failed = webhookDeliveryRepository.findByTriggerIdAndDeliveryId(triggerId, "deliv-0002")
                .orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
        assertThat(failed.getFailureReason()).isNotBlank();

        // Re-submitting previously FAILED delivery -> 409 Conflict (must NOT return 200 OK DUPLICATE - S59-AUD-02)
        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", validSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isConflict());

        // Disable trigger -> 409 on ingress
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/disable")
                        .header("Authorization", user1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        mockMvc.perform(post("/api/v1/webhooks/ingest/github-push-hook")
                        .header("X-Webhook-Signature", validSig)
                        .header("X-Webhook-Timestamp", String.valueOf(nowSec))
                        .header("X-Webhook-Delivery", "deliv-0003")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isConflict());
    }

    @Test
    void workflowTriggerFacadeAggregatesOwnedConfigurationWithLegacyMetadataAndSafePaging() throws Exception {
        String ownerJwt = mintJwt(303L);
        String otherUserJwt = mintJwt(404L);

        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setConfig(Map.of("message", "facade"));

        CreateWorkflowRequest wfReq = new CreateWorkflowRequest();
        wfReq.setName("Slice 2 Facade WF");
        wfReq.setGoal("Aggregate live triggers");
        wfReq.setTasks(List.of(task));
        Workflow wf = workflowService.createWorkflow(wfReq, 303L);
        wf.setScheduled(true);
        wf.setScheduledAt(java.time.LocalDateTime.of(2027, 1, 15, 10, 30));
        wf = workflowRepository.saveAndFlush(wf);

        long firstScheduleId = -1L;
        long secondScheduleId = -1L;
        for (String name : List.of("Facade schedule one", "Facade schedule two")) {
            MvcResult scheduleRes = mockMvc.perform(post("/api/v1/schedules")
                            .header("Authorization", ownerJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "workflowId", wf.getId(),
                                    "name", name,
                                    "cronExpression", "0 0 9 * * *",
                                    "timezone", "UTC",
                                    "enabled", false,
                                    "versionPolicy", "PINNED_VERSION",
                                    "pinnedVersionNumber", 1,
                                    "missedFirePolicy", "SKIP",
                                    "concurrencyPolicy", "FORBID_OVERLAPPING"
                            ))))
                    .andExpect(status().isCreated())
                    .andReturn();
            long id = objectMapper.readTree(scheduleRes.getResponse().getContentAsString()).get("id").asLong();
            if (firstScheduleId < 0) firstScheduleId = id;
            else secondScheduleId = id;
        }

        MvcResult webhookRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", "slice2-facade-hook",
                                "name", "Facade Hook",
                                "eventType", "facade.event",
                                "replayWindowSeconds", 300
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long webhookId = objectMapper.readTree(webhookRes.getResponse().getContentAsString()).get("id").asLong();

        MvcResult formRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "formKey", "slice2-facade-form",
                                "name", "Facade Form",
                                "fields", List.of(Map.of(
                                        "name", "email",
                                        "label", "Email",
                                        "type", "email",
                                        "required", true
                                ))
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long formId = objectMapper.readTree(formRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", wf.getId())
                        .header("Authorization", ownerJwt)
                        .param("size", "1")
                        .param("sort", "nextFireAt,asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workflowId").value(wf.getId()))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.legacySchedule.scheduled").value(true))
                .andExpect(jsonPath("$.legacySchedule.scheduledAt").value("2027-01-15T10:30"))
                .andExpect(jsonPath("$.schedules.totalElements").value(2))
                .andExpect(jsonPath("$.schedules.content.length()").value(1))
                .andExpect(jsonPath("$.schedules.content[0].id").value(secondScheduleId))
                .andExpect(jsonPath("$.schedules.content[0].pinnedVersionNumber").value(1))
                .andExpect(jsonPath("$.webhooks.content[0].id").value(webhookId))
                .andExpect(jsonPath("$.webhooks.content[0].signingSecret").doesNotExist())
                .andExpect(jsonPath("$.forms.content[0].id").value(formId));

        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", wf.getId()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", wf.getId())
                        .header("Authorization", otherUserJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", wf.getId() + 100000)
                        .header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());

        // The facade is read-only; authoritative resources remain reloadable and independently managed.
        mockMvc.perform(get("/api/v1/schedules/{id}", firstScheduleId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(get("/api/v1/webhooks/triggers/{id}", webhookId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
        mockMvc.perform(get("/api/v1/forms/triggers/{id}", formId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
    }

    @Test
    void webhookUsesCurrentImmutableVersionAtDispatchAndKeepsIdempotentOutboxSemantics() throws Exception {
        String ownerJwt = mintJwt(707L);
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("noop");
        task.setName("Versioned task");
        task.setTaskType("NOOP");

        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName("Versioned Webhook WF");
        createReq.setGoal("Resolve current version when an event arrives");
        createReq.setTasks(List.of(task));
        Workflow wf = workflowService.createWorkflow(createReq, 707L);

        MvcResult createdRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", "slice2-versioned-hook",
                                "name", "Versioned Hook",
                                "eventType", "version.event"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createdRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();
        String secret = created.get("signingSecret").asText();

        UpdateWorkflowRequest updateReq = new UpdateWorkflowRequest();
        updateReq.setName("Versioned Webhook WF v2");
        updateReq.setGoal("Version 2 must be snapshotted");
        updateReq.setExpectedVersion(1);
        updateReq.setTasks(List.of(task));
        workflowService.updateWorkflow(wf.getId(), updateReq, 707L);

        long timestamp = Instant.now().getEpochSecond();
        byte[] payload = "{\"event\":\"version-check\"}".getBytes(StandardCharsets.UTF_8);
        String signature = "sha256=" + WebhookSecurityValidator.computeHmacSha256Hex(secret, timestamp, payload);
        MvcResult dispatchRes = mockMvc.perform(post("/api/v1/webhooks/ingest/slice2-versioned-hook")
                        .header("X-Webhook-Signature", signature)
                        .header("X-Webhook-Timestamp", String.valueOf(timestamp))
                        .header("X-Webhook-Delivery", "slice2-version-delivery-1")
                        .header("X-Webhook-Event", "version.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andReturn();
        long executionId = objectMapper.readTree(dispatchRes.getResponse().getContentAsString())
                .get("executionId").asLong();

        var execution = workflowExecutionRepository.findById(executionId).orElseThrow();
        assertThat(execution.getVersionNumber()).isEqualTo(2);
        assertThat(execution.getVersionId()).isEqualTo(
                workflowRepository.findById(wf.getId()).orElseThrow().getCurrentVersionId()
        );
        Long outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orchestrator_outbox_events WHERE aggregate_id = ? AND event_type = 'WorkflowExecutionRequestEvent'",
                Long.class,
                String.valueOf(wf.getId())
        );
        assertThat(outboxCount).isEqualTo(1L);

        mockMvc.perform(post("/api/v1/webhooks/ingest/slice2-versioned-hook")
                        .header("X-Webhook-Signature", signature)
                        .header("X-Webhook-Timestamp", String.valueOf(timestamp))
                        .header("X-Webhook-Delivery", "slice2-version-delivery-1")
                        .header("X-Webhook-Event", "version.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.executionId").value(executionId));
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);

        mockMvc.perform(post("/api/v1/webhooks/triggers/{id}/disable", triggerId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(post("/api/v1/webhooks/ingest/slice2-versioned-hook")
                        .header("X-Webhook-Signature", signature)
                        .header("X-Webhook-Timestamp", String.valueOf(timestamp))
                        .header("X-Webhook-Delivery", "slice2-version-delivery-disabled")
                        .header("X-Webhook-Event", "version.event")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isConflict());
    }
}
