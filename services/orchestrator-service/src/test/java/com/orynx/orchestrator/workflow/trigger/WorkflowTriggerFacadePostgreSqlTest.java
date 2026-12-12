package com.orynx.orchestrator.workflow.trigger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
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

/**
 * Slice 2 integration coverage for the unified workflow trigger facade.
 *
 * <p>The facade is a read-only aggregation over the authoritative schedule, webhook and form
 * stores. It must not own a new trigger table, it must not leak webhook secrets, and it must
 * preserve the existing workflow version semantics: schedules may stay pinned to an immutable
 * version while webhook/form triggers always dispatch the current version at delivery time.</p>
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
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false",
        "orynx.chain.poller.enabled=false",
        "orynx.forms.poller.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class WorkflowTriggerFacadePostgreSqlTest {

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
            .withDatabaseName("orynx_orch_trigger_facade_test")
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

    private CreateWorkflowTaskRequest echoTask() {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "slice2"));
        return task;
    }

    private Workflow createWorkflow(long userId, String name) {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Unified trigger vertical slice");
        req.setTasks(List.of(echoTask()));
        return workflowService.createWorkflow(req, userId);
    }

    private long createSchedule(
            String jwt,
            Long workflowId,
            String name,
            String versionPolicy,
            Integer pinnedVersionNumber
    ) throws Exception {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("workflowId", workflowId);
        body.put("name", name);
        body.put("cronExpression", "0 0 9 * * *");
        body.put("timezone", "UTC");
        body.put("enabled", false);
        body.put("versionPolicy", versionPolicy);
        if (pinnedVersionNumber != null) {
            body.put("pinnedVersionNumber", pinnedVersionNumber);
        }
        body.put("missedFirePolicy", "SKIP");
        body.put("concurrencyPolicy", "FORBID_OVERLAPPING");

        MvcResult res = mockMvc.perform(post("/api/v1/schedules")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private long createWebhook(String jwt, Long workflowId, String triggerKey) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", workflowId,
                                "triggerKey", triggerKey,
                                "name", "Facade webhook",
                                "eventType", "facade.event",
                                "replayWindowSeconds", 300
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private long createForm(String jwt, Long workflowId, String formKey) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", workflowId,
                                "formKey", formKey,
                                "name", "Facade form",
                                "fields", List.of(Map.of(
                                        "name", "email",
                                        "label", "Email",
                                        "type", "email",
                                        "required", true
                                ))
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private JsonNode facadeBody(String jwt, Long workflowId) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/workflows/{id}/triggers", workflowId)
                        .header("Authorization", jwt))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private static JsonNode findById(JsonNode page, long id) {
        for (JsonNode node : page.get("content")) {
            if (node.get("id").asLong() == id) {
                return node;
            }
        }
        throw new AssertionError("No record with id " + id + " in " + page);
    }

    @Test
    void unifiedFacadeAggregatesAuthoritativeTriggersAndPreservesVersionSemantics() throws Exception {
        long ownerId = 8101L;
        String ownerJwt = mintJwt(ownerId);

        Workflow workflow = createWorkflow(ownerId, "Unified Trigger WF");
        long pinnedScheduleId = createSchedule(ownerJwt, workflow.getId(), "Pinned schedule", "PINNED_VERSION", 1);
        long currentScheduleId = createSchedule(ownerJwt, workflow.getId(), "Current schedule", "CURRENT_VERSION_AT_FIRE_TIME", null);
        long webhookId = createWebhook(ownerJwt, workflow.getId(), "slice2-unified-hook");
        long formId = createForm(ownerJwt, workflow.getId(), "slice2-unified-form");

        // Publishing a new immutable workflow version must not mutate any trigger configuration.
        UpdateWorkflowRequest updateReq = new UpdateWorkflowRequest();
        updateReq.setName("Unified Trigger WF v2");
        updateReq.setGoal("Published v2");
        updateReq.setExpectedVersion(1);
        updateReq.setTasks(List.of(echoTask()));
        workflowService.updateWorkflow(workflow.getId(), updateReq, ownerId);

        JsonNode facade = facadeBody(ownerJwt, workflow.getId());

        assertThat(facade.get("workflowId").asLong()).isEqualTo(workflow.getId());
        assertThat(facade.get("currentVersion").asInt()).isEqualTo(2);
        assertThat(facade.get("legacySchedule").get("scheduled").asBoolean()).isFalse();

        assertThat(facade.get("schedules").get("totalElements").asInt()).isEqualTo(2);
        JsonNode pinned = findById(facade.get("schedules"), pinnedScheduleId);
        assertThat(pinned.get("versionPolicy").asText()).isEqualTo("PINNED_VERSION");
        assertThat(pinned.get("pinnedVersionNumber").asInt()).isEqualTo(1);
        assertThat(pinned.get("enabled").asBoolean()).isFalse();

        JsonNode current = findById(facade.get("schedules"), currentScheduleId);
        assertThat(current.get("versionPolicy").asText()).isEqualTo("CURRENT_VERSION_AT_FIRE_TIME");
        assertThat(current.get("pinnedVersionNumber").isNull()).isTrue();

        assertThat(facade.get("webhooks").get("totalElements").asInt()).isEqualTo(1);
        JsonNode webhook = findById(facade.get("webhooks"), webhookId);
        assertThat(webhook.get("triggerKey").asText()).isEqualTo("slice2-unified-hook");
        assertThat(webhook.get("enabled").asBoolean()).isTrue();
        // Secrets are returned exactly once, at registration time: the facade never returns a value.
        assertThat(webhook.get("signingSecret").isNull()).isTrue();
        assertThat(webhook.has("encryptedSecret")).isFalse();

        assertThat(facade.get("forms").get("totalElements").asInt()).isEqualTo(1);
        JsonNode form = findById(facade.get("forms"), formId);
        assertThat(form.get("formKey").asText()).isEqualTo("slice2-unified-form");
        assertThat(form.get("fields").size()).isEqualTo(1);

        // Reloading the facade is stable: it is a projection of the authoritative stores.
        JsonNode reloaded = facadeBody(ownerJwt, workflow.getId());
        assertThat(reloaded.get("currentVersion").asInt()).isEqualTo(2);
        assertThat(findById(reloaded.get("schedules"), pinnedScheduleId).get("pinnedVersionNumber").asInt()).isEqualTo(1);
        assertThat(findById(reloaded.get("webhooks"), webhookId).get("id").asLong()).isEqualTo(webhookId);
        assertThat(findById(reloaded.get("forms"), formId).get("id").asLong()).isEqualTo(formId);
    }

    @Test
    void unifiedFacadeEnforcesAuthenticationOwnershipAndWorkflowIsolation() throws Exception {
        long ownerId = 8201L;
        String ownerJwt = mintJwt(ownerId);
        String otherJwt = mintJwt(8301L);

        Workflow workflowA = createWorkflow(ownerId, "Isolation WF A");
        Workflow workflowB = createWorkflow(ownerId, "Isolation WF B");
        long webhookOnB = createWebhook(ownerJwt, workflowB.getId(), "slice2-isolation-hook");

        // Triggers of another workflow must never appear in this workflow's facade.
        JsonNode facadeA = facadeBody(ownerJwt, workflowA.getId());
        assertThat(facadeA.get("webhooks").get("totalElements").asInt()).isZero();
        assertThat(facadeA.get("schedules").get("totalElements").asInt()).isZero();
        assertThat(facadeA.get("forms").get("totalElements").asInt()).isZero();

        JsonNode facadeB = facadeBody(ownerJwt, workflowB.getId());
        assertThat(findById(facadeB.get("webhooks"), webhookOnB).get("workflowId").asLong()).isEqualTo(workflowB.getId());

        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", workflowA.getId()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", workflowA.getId())
                        .header("Authorization", otherJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/workflows/{id}/triggers", workflowA.getId() + 100_000)
                        .header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());
    }

    @Test
    void unifiedFacadeReflectsAuthoritativeLifecycleChanges() throws Exception {
        long ownerId = 8401L;
        String ownerJwt = mintJwt(ownerId);

        Workflow workflow = createWorkflow(ownerId, "Lifecycle WF");
        long scheduleId = createSchedule(ownerJwt, workflow.getId(), "Lifecycle schedule", "CURRENT_VERSION_AT_FIRE_TIME", null);
        long webhookId = createWebhook(ownerJwt, workflow.getId(), "slice2-lifecycle-hook");
        long formId = createForm(ownerJwt, workflow.getId(), "slice2-lifecycle-form");

        mockMvc.perform(post("/api/v1/schedules/{id}/disable", scheduleId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(post("/api/v1/schedules/{id}/pause", scheduleId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paused").value(true));
        mockMvc.perform(post("/api/v1/webhooks/triggers/{id}/disable", webhookId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(post("/api/v1/forms/triggers/{id}/disable", formId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        JsonNode disabled = facadeBody(ownerJwt, workflow.getId());
        assertThat(findById(disabled.get("schedules"), scheduleId).get("enabled").asBoolean()).isFalse();
        assertThat(findById(disabled.get("schedules"), scheduleId).get("paused").asBoolean()).isTrue();
        assertThat(findById(disabled.get("webhooks"), webhookId).get("enabled").asBoolean()).isFalse();
        assertThat(findById(disabled.get("forms"), formId).get("enabled").asBoolean()).isFalse();

        mockMvc.perform(post("/api/v1/schedules/{id}/enable", scheduleId).header("Authorization", ownerJwt))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/schedules/{id}/resume", scheduleId).header("Authorization", ownerJwt))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/webhooks/triggers/{id}/enable", webhookId).header("Authorization", ownerJwt))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/forms/triggers/{id}/enable", formId).header("Authorization", ownerJwt))
                .andExpect(status().isOk());

        JsonNode reenabled = facadeBody(ownerJwt, workflow.getId());
        assertThat(findById(reenabled.get("schedules"), scheduleId).get("enabled").asBoolean()).isTrue();
        assertThat(findById(reenabled.get("schedules"), scheduleId).get("paused").asBoolean()).isFalse();
        assertThat(findById(reenabled.get("webhooks"), webhookId).get("enabled").asBoolean()).isTrue();
        assertThat(findById(reenabled.get("forms"), formId).get("enabled").asBoolean()).isTrue();
    }

    @Test
    void facadeCurrentVersionTracksPublishedWorkflowVersionsWithoutMutatingTriggerState() throws Exception {
        long ownerId = 8501L;
        String ownerJwt = mintJwt(ownerId);

        Workflow workflow = createWorkflow(ownerId, "Version Tracking WF");
        long webhookId = createWebhook(ownerJwt, workflow.getId(), "slice2-version-tracking-hook");

        assertThat(facadeBody(ownerJwt, workflow.getId()).get("currentVersion").asInt()).isEqualTo(1);

        UpdateWorkflowRequest updateReq = new UpdateWorkflowRequest();
        updateReq.setName("Version Tracking WF v2");
        updateReq.setGoal("Published v2");
        updateReq.setExpectedVersion(1);
        updateReq.setTasks(List.of(echoTask()));
        workflowService.updateWorkflow(workflow.getId(), updateReq, ownerId);

        JsonNode facade = facadeBody(ownerJwt, workflow.getId());
        assertThat(facade.get("currentVersion").asInt()).isEqualTo(2);
        assertThat(workflowRepository.findById(workflow.getId()).orElseThrow().getCurrentVersion().intValue()).isEqualTo(2);
        assertThat(findById(facade.get("webhooks"), webhookId).get("enabled").asBoolean()).isTrue();
    }
}
