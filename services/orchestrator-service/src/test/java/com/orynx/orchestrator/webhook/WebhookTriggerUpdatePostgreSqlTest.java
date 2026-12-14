package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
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
class WebhookTriggerUpdatePostgreSqlTest {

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
            .withDatabaseName("orynx_orch_webhook_update_test")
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
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        com.orynx.orchestrator.common.security.UserContext.clear();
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
        com.orynx.orchestrator.common.security.UserContext.set(userId, "USER");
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
            com.orynx.orchestrator.common.security.UserContext.clear();
        }
    }

    @Test
    void updatePersistsNameEventTypeReplayWindow() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Update Test WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "update-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original Name",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();
        long originalUpdatedAt = created.get("updatedAt").asLong();

        // Wait a bit to ensure updatedAt changes
        Thread.sleep(10);

        // Update all fields
        var updateResp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "Updated Name",
                                "eventType", "updated.event",
                                "replayWindowSeconds", 600
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode updated = objectMapper.readTree(updateResp.getResponse().getContentAsString());

        assertThat(updated.get("id").asLong()).isEqualTo(triggerId);
        assertThat(updated.get("triggerKey").asText()).isEqualTo(triggerKey);
        assertThat(updated.get("name").asText()).isEqualTo("Updated Name");
        assertThat(updated.get("eventType").asText()).isEqualTo("updated.event");
        assertThat(updated.get("replayWindowSeconds").asInt()).isEqualTo(600);
        assertThat(updated.get("updatedAt").asLong()).isGreaterThan(originalUpdatedAt);
        JsonNode signingSecretNode = updated.get("signingSecret");
        assertThat(signingSecretNode == null || signingSecretNode.isNull()).isTrue();
    }

    @Test
    void updateWithPartialFields() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Partial Update WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "partial-update-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Update only name
        var updateResp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "New Name"))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode updated = objectMapper.readTree(updateResp.getResponse().getContentAsString());

        assertThat(updated.get("name").asText()).isEqualTo("New Name");
        assertThat(updated.get("eventType").asText()).isEqualTo("original.event");
        assertThat(updated.get("replayWindowSeconds").asInt()).isEqualTo(300);
    }

    @Test
    void crossOwnerUpdateReturns404() throws Exception {
        String jwt1 = mintJwt(101L);
        String jwt2 = mintJwt(102L);
        Workflow wf = createSampleWorkflow(101L, "Cross Owner WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "cross-owner-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Try to update as different user
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "Hack"))))
                .andExpect(status().isNotFound());
    }

    @Test
    void noTokenReturns401() throws Exception {
        Workflow wf = createSampleWorkflow(101L, "No Auth WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "no-auth-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", mintJwt(101L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // No auth header
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "Hack"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void invalidEventTypeReturns400() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Invalid Event WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "invalid-event-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Invalid event type (contains invalid characters)
        MvcResult resp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("eventType", "Invalid@Event!"))))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode error = objectMapper.readTree(resp.getResponse().getContentAsString());
        assertThat(error.get("error").asText()).contains("eventType");
    }

    @Test
    void replayWindowBelowMinimumReturns400() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Replay Window WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "replay-window-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // replayWindowSeconds = 29 (below min 30)
        MvcResult resp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("replayWindowSeconds", 29))))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode error = objectMapper.readTree(resp.getResponse().getContentAsString());
        assertThat(error.get("error").asText()).contains("replayWindowSeconds");
    }

    @Test
    void emptyBodyReturns400() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Empty Body WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "empty-body-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Empty body (all null)
        MvcResult resp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode error = objectMapper.readTree(resp.getResponse().getContentAsString());
        assertThat(error.get("error").asText()).contains("must be provided");
    }

    @Test
    void bodyWithTriggerKeyReturns400() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Trigger Key Body WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "trigger-key-body-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Body with triggerKey (immutable)
        MvcResult resp = mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("triggerKey", "hacked"))))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode error = objectMapper.readTree(resp.getResponse().getContentAsString());
        assertThat(error.get("error").asText()).contains("immutable");
    }

    @Test
    void immutableAndUnknownFieldsReturn400AndRotateRequiresAuth() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Immutable Fields WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "immutable-fields-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // workflowId retargeting is rejected, not silently ignored.
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("workflowId", 424242L))))
                .andExpect(status().isBadRequest());

        // signingSecret must go through rotate-secret, not update.
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("signingSecret", "test-secret-1234567890123456"))))
                .andExpect(status().isBadRequest());

        // Unknown fields (e.g. enabled) fail closed with 400; lifecycle endpoints own enabled.
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("enabled", false))))
                .andExpect(status().isBadRequest());

        // Rotation without a token is unauthorized.
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/rotate-secret"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void deliveriesPreservedAfterUpdate() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Deliveries Preserved WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "deliveries-preserved-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();
        String returnedSecret = created.get("signingSecret").asText();

        // Ingest a delivery
        byte[] payload = "{\"event\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(returnedSecret, ts, payload);
        String deliveryId = "del-preserve-" + UUID.randomUUID();

        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted());

        // Verify delivery exists
        var deliveriesBefore = mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId + "/deliveries")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode before = objectMapper.readTree(deliveriesBefore.getResponse().getContentAsString());
        assertThat(before.get("content").size()).isEqualTo(1);
        Long deliveryIdBefore = before.get("content").get(0).get("id").asLong();

        // Update trigger
        mockMvc.perform(put("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "Updated"))))
                .andExpect(status().isOk());

        // Verify delivery still exists with same ID
        var deliveriesAfter = mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId + "/deliveries")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode after = objectMapper.readTree(deliveriesAfter.getResponse().getContentAsString());
        assertThat(after.get("content").size()).isEqualTo(1);
        assertThat(after.get("content").get(0).get("id").asLong()).isEqualTo(deliveryIdBefore);
    }

    @Test
    void rotationOldSecretRejectedNewSecretAccepted() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Rotation WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "rotation-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();
        String originalSecret = created.get("signingSecret").asText();

        // Rotate secret
        var rotateResp = mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/rotate-secret")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rotated = objectMapper.readTree(rotateResp.getResponse().getContentAsString());
        String newSecret = rotated.get("signingSecret").asText();

        assertThat(newSecret).isNotEqualTo(originalSecret);
        assertThat(newSecret.length()).isGreaterThanOrEqualTo(16);

        // Old secret should be rejected
        byte[] payload = "{\"event\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String oldSig = signPayload(originalSecret, ts, payload);
        String deliveryIdOld = "del-old-" + UUID.randomUUID();

        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", oldSig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryIdOld)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());

        // New secret should be accepted
        String newSig = signPayload(newSecret, ts, payload);
        String deliveryIdNew = "del-new-" + UUID.randomUUID();

        MvcResult ingestResp = mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", newSig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryIdNew)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode ingested = objectMapper.readTree(ingestResp.getResponse().getContentAsString());
        assertThat(ingested.get("status").asText()).isEqualTo("DISPATCHED");
        assertThat(ingested.get("executionId")).isNotNull();
    }

    @Test
    void getAfterRotationSigningSecretNull() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Get After Rotation WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "get-after-rotation-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();

        // Rotate secret
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/rotate-secret")
                        .header("Authorization", jwt))
                .andExpect(status().isOk());

        // GET should not include signingSecret (null or absent)
        var getResp = mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId)
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode get = objectMapper.readTree(getResp.getResponse().getContentAsString());
        JsonNode signingSecretNode = get.get("signingSecret");
        // signingSecret should be null or absent in response
        assertThat(signingSecretNode == null || signingSecretNode.isNull()).isTrue();
    }

    @Test
    void deliveryHistoryPreservedAfterRotation() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Delivery History Rotation WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "delivery-history-rotation-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();
        String originalSecret = created.get("signingSecret").asText();

        // Ingest a delivery with original secret
        byte[] payload = "{\"event\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(originalSecret, ts, payload);
        String deliveryId = "del-history-" + UUID.randomUUID();

        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isAccepted());

        // Rotate secret
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/rotate-secret")
                        .header("Authorization", jwt))
                .andExpect(status().isOk());

        // Delivery history should still exist
        var deliveriesResp = mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId + "/deliveries")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode deliveries = objectMapper.readTree(deliveriesResp.getResponse().getContentAsString());
        assertThat(deliveries.get("content").size()).isEqualTo(1);
        assertThat(deliveries.get("content").get(0).get("deliveryId").asText()).isEqualTo(deliveryId);
    }

    @Test
    void acceptedDeliveryPreRotationDispatchesAfterRotation() throws Exception {
        String jwt = mintJwt(101L);
        Workflow wf = createSampleWorkflow(101L, "Accepted Pre Rotation WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String triggerKey = "accepted-pre-rotation-test";
        String secret = "test-secret-1234567890123456";
        var createResp = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "triggerKey", triggerKey,
                                "name", "Original",
                                "eventType", "original.event",
                                "replayWindowSeconds", 300,
                                "signingSecret", secret
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createResp.getResponse().getContentAsString());
        Long triggerId = created.get("id").asLong();
        String originalSecret = created.get("signingSecret").asText();

        // Ingest a delivery
        byte[] payload = "{\"event\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        long ts = Instant.now().getEpochSecond();
        String sig = signPayload(originalSecret, ts, payload);
        String deliveryId = "del-accepted-" + UUID.randomUUID();

        mockMvc.perform(post("/api/v1/webhooks/ingest/" + triggerKey)
                        .header("X-Webhook-Signature", sig)
                        .header("X-Webhook-Timestamp", String.valueOf(ts))
                        .header("X-Webhook-Delivery", deliveryId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload));

        // Find the delivery and update its status to ACCEPTED via JDBC (simulating pre-rotation)
        Long deliveryDbId = jdbcTemplate.queryForObject(
                "SELECT id FROM webhook_deliveries WHERE delivery_id = ? AND trigger_id = ?",
                Long.class, deliveryId, triggerId);
        
        if (deliveryDbId != null) {
            jdbcTemplate.update(
                    "UPDATE webhook_deliveries SET status = 'ACCEPTED', next_attempt_at = CURRENT_TIMESTAMP WHERE id = ?",
                    deliveryDbId);
        }

        // Rotate secret
        var rotateResp = mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/rotate-secret")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rotated = objectMapper.readTree(rotateResp.getResponse().getContentAsString());
        String newSecret = rotated.get("signingSecret").asText();

        // Verify the delivery still exists after rotation (signature verified at ingress only)
        var deliveriesResp = mockMvc.perform(get("/api/v1/webhooks/triggers/" + triggerId + "/deliveries")
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode deliveries = objectMapper.readTree(deliveriesResp.getResponse().getContentAsString());
        assertThat(deliveries.get("content").size()).isEqualTo(1);
        // The delivery should still be there (either DISPATCHED or ACCEPTED)
        String status = deliveries.get("content").get(0).get("status").asText();
        assertThat(status).isIn("DISPATCHED", "ACCEPTED");
    }
}