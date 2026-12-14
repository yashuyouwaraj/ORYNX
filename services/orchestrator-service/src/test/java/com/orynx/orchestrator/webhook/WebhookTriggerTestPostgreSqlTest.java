package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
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
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
class WebhookTriggerTestPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_webhook_test_m1b")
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

    @MockBean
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

    private String signPayload(String secret, long timestamp, byte[] body) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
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

    private long countOutbox() {
        Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orchestrator_outbox_events", Long.class);
        return c != null ? c : 0L;
    }

    @Test
    void testEndpoint_validServerGenerated_noSideEffects() throws Exception {
        String jwt = mintJwt(810L);
        Workflow wf = createSampleWorkflow(810L, "Webhook Test WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Create trigger and capture secret
        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test-%s",
                  "name": "WT Test",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();
        String secret = created.get("signingSecret").asText();

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String payload = "{\"hello\":\"world\"}";
        long ts = Instant.now().getEpochSecond();
        String testBody = objectMapper.writeValueAsString(Map.of(
                "payload", payload,
                "timestamp", String.valueOf(ts),
                "eventType", "ping",
                "deliveryId", "test-deliv-001"
        ));

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testBody))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isTrue();
                    assertThat(body.get("signatureMode").asText()).isEqualTo("server-generated");
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void testEndpoint_invalidSignature_noSideEffects() throws Exception {
        String jwt = mintJwt(811L);
        Workflow wf = createSampleWorkflow(811L, "Webhook Test WF2");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test2-%s",
                  "name": "WT Test 2",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String payload = "{\"hello\":\"world\"}";
        long ts = Instant.now().getEpochSecond();
        String testBody = objectMapper.writeValueAsString(Map.of(
                "payload", payload,
                "timestamp", String.valueOf(ts),
                "eventType", "ping",
                "deliveryId", "test-deliv-002",
                "signature", "sha256=" + "0".repeat(64)
        ));

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testBody))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void testEndpoint_unauthenticated_returns401() throws Exception {
        mockMvc.perform(post("/api/v1/webhooks/triggers/999/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payload\":\"{}\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void testEndpoint_crossOwner_returns404() throws Exception {
        String jwtA = mintJwt(820L);
        String jwtB = mintJwt(821L);
        Workflow wf = createSampleWorkflow(820L, "Webhook Test WF3");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test3-%s",
                  "name": "WT Test 3",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwtB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payload\":\"{}\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testEndpoint_disabledTrigger_stillValidates_noSideEffects() throws Exception {
        String jwt = mintJwt(830L);
        Workflow wf = createSampleWorkflow(830L, "Webhook Test WF4");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test4-%s",
                  "name": "WT Test 4",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        // disable
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/disable")
                        .header("Authorization", jwt))
                .andExpect(status().isOk());

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String payload = "{\"hello\":\"world\"}";
        long ts = Instant.now().getEpochSecond();
        String testBody = objectMapper.writeValueAsString(Map.of(
                "payload", payload,
                "timestamp", String.valueOf(ts),
                "eventType", "ping",
                "deliveryId", "test-deliv-003"
        ));

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testBody))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isTrue();
                });

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void testEndpoint_invalidEventType_noSideEffects() throws Exception {
        String jwt = mintJwt(840L);
        Workflow wf = createSampleWorkflow(840L, "Webhook Test WF5");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test5-%s",
                  "name": "WT Test 5",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String payload = "{\"hello\":\"world\"}";
        long ts = Instant.now().getEpochSecond();
        String testBody = objectMapper.writeValueAsString(Map.of(
                "payload", payload,
                "timestamp", String.valueOf(ts),
                "eventType", "wrong.event",
                "deliveryId", "test-deliv-004"
        ));

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testBody))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void testEndpoint_invalidPayload_noSideEffects() throws Exception {
        String jwt = mintJwt(850L);
        Workflow wf = createSampleWorkflow(850L, "Webhook Test WF6");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test6-%s",
                  "name": "WT Test 6",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String testBody = objectMapper.writeValueAsString(Map.of(
                "payload", "not-json",
                "eventType", "ping",
                "deliveryId", "test-deliv-005"
        ));

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testBody))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void testEndpoint_missingPayload_returns400() throws Exception {
        String jwt = mintJwt(860L);
        Workflow wf = createSampleWorkflow(860L, "Webhook Test WF7");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test7-%s",
                  "name": "WT Test 7",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void testEndpoint_nonexistentTrigger_returns404() throws Exception {
        String jwt = mintJwt(870L);
        mockMvc.perform(post("/api/v1/webhooks/triggers/999999/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payload\":\"{}\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testEndpoint_concurrentValid_noSideEffects() throws Exception {
        String jwt = mintJwt(880L);
        Workflow wf = createSampleWorkflow(880L, "Webhook Test WF Concurrent");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        String createJson = """
                {
                  "workflowId": %d,
                  "triggerKey": "wt-test-conc-%s",
                  "name": "WT Test Concurrent",
                  "eventType": "ping",
                  "replayWindowSeconds": 300
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/webhooks/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createJson))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long triggerId = created.get("id").asLong();

        long beforeDeliveries = deliveryRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            reset(kafkaProducer);
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    String payload = "{\"hello\":\"world\"}";
                    long ts = Instant.now().getEpochSecond();
                    String testBody = objectMapper.writeValueAsString(Map.of(
                            "payload", payload,
                            "timestamp", String.valueOf(ts),
                            "eventType", "ping",
                            "deliveryId", "test-conc-" + UUID.randomUUID().toString().substring(0, 8)
                    ));
                    MvcResult res = mockMvc.perform(post("/api/v1/webhooks/triggers/" + triggerId + "/test")
                                    .header("Authorization", jwt)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(testBody))
                            .andReturn();
                    int sc = res.getResponse().getStatus();
                    if (sc == 200) {
                        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
                        assertThat(body.get("valid").asBoolean()).isTrue();
                        assertThat(body.has("issues")).isTrue();
                    }
                    return sc;
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Integer> future : futures) {
                assertThat(future.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(deliveryRepository.count()).isEqualTo(beforeDeliveries);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }
}
