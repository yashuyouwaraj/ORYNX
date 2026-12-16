package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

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
        "orynx.connectors.poller.enabled=false",
        "orynx.connectors.polling.enabled=false",
        "orynx.connectors.lease-seconds=10",
        "orynx.connectors.max-attempts=3",
        "orynx.connectors.base-backoff-ms=50",
        "orynx.connectors.max-backoff-ms=500",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class ConnectorPlatformPostgreSqlTest {

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) TimeZone.setDefault(previousTimeZone);
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_connectors_test")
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

    @Autowired private MockMvc mockMvc;
    @Autowired private WorkflowService workflowService;
    @Autowired private WorkflowRepository workflowRepository;
    @Autowired private WorkflowExecutionRepository workflowExecutionRepository;
    @Autowired private WorkflowTaskRepository workflowTaskRepository;
    @Autowired private ConnectorConnectionRepository connectionRepository;
    @Autowired private ConnectorSubscriptionRepository subscriptionRepository;
    @Autowired private ConnectorDeliveryRepository deliveryRepository;
    @Autowired private ConnectorDeliveryStore deliveryStore;
    @Autowired private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Autowired private ConnectorPollingCoordinator pollingCoordinator;
    @Autowired private GmailConnectorHandler gmailHandler;
    @Autowired private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        deliveryRepository.deleteAll();
        subscriptionRepository.deleteAll();
        connectionRepository.deleteAll();
        workflowExecutionRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String jwt(long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.test")
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setId(UUID.randomUUID().toString())
                .setIssuedAt(new Date())
                .setExpiration(Date.from(Instant.now().plusSeconds(3600)))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Long createWorkflow(long userId, String name) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("t1");
        task.setName("Step 1");
        task.setTaskType("HTTP_CALL");
        task.setExecutionOrder(1);
        task.setConfig(Map.of("url", "https://example.com"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Automated connector test workflow");
        req.setTasks(List.of(task));
        Workflow wf = workflowService.createWorkflow(req, userId);
        return wf.getId();
    }

    @Test
    void providersCatalog_andTenantIsolation_andEncryptedCredentials() throws Exception {
        // 1. Unauthenticated rejected with 401
        mockMvc.perform(get("/api/v1/connectors/connections"))
                .andExpect(status().isUnauthorized());

        // 2. Providers catalog lists 5 supported + Microsoft compatibility entry
        mockMvc.perform(get("/api/v1/connectors/providers")
                        .header("Authorization", "Bearer " + jwt(101L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.provider=='GITHUB' && @.status=='SUPPORTED')]").exists())
                .andExpect(jsonPath("$[?(@.provider=='GMAIL' && @.status=='SUPPORTED')]").exists())
                .andExpect(jsonPath("$[?(@.provider=='GOOGLE_SHEETS' && @.status=='SUPPORTED')]").exists())
                .andExpect(jsonPath("$[?(@.provider=='GOOGLE_DRIVE' && @.status=='SUPPORTED')]").exists())
                .andExpect(jsonPath("$[?(@.provider=='SLACK' && @.status=='SUPPORTED')]").exists())
                .andExpect(jsonPath("$[?(@.provider=='MICROSOFT_ONEDRIVE' && @.status=='COMPATIBLE_NOT_IMPLEMENTED')]").exists());

        // 3. Create GitHub connection — credentials encrypted at rest, never returned in response
        MvcResult connRes = mockMvc.perform(post("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + jwt(101L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "provider": "GITHUB",
                                  "displayName": "Orynx Org App",
                                  "externalAccountId": "inst-991",
                                  "authType": "GITHUB_APP",
                                  "scopes": ["issues:read", "pull_requests:read"],
                                  "credentials": {"installationToken": "ghs_super_secret_token"}
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(connRes.getResponse().getContentAsString()).doesNotContain("ghs_super_secret_token");

        Map<String, Object> connMap = objectMapper.readValue(connRes.getResponse().getContentAsString(), new TypeReference<>() {});
        long connId = ((Number) connMap.get("id")).longValue();

        String ciphertext = jdbcTemplate.queryForObject(
                "SELECT credentials_ciphertext FROM connector_connections WHERE id = ?",
                String.class, connId);
        assertThat(ciphertext).isNotBlank().doesNotContain("ghs_super_secret_token");

        // 4. Cross-owner access returns 404 (no existence leak)
        mockMvc.perform(delete("/api/v1/connectors/connections/" + connId)
                        .header("Authorization", "Bearer " + jwt(202L)))
                .andExpect(status().isNotFound());
    }

    @Test
    void githubWebhook_endToEnd_secretRotation_dedup_concurrent_andTestEventIsolation() throws Exception {
        long userId = 101L;
        long wfId = createWorkflow(userId, "GitHub Automation");

        MvcResult connRes = mockMvc.perform(post("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + jwt(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"GITHUB","displayName":"GH App","externalAccountId":"inst-1",
                                 "authType":"GITHUB_APP","credentials":{"installationId":"inst-1"}}
                                """))
                .andExpect(status().isCreated()).andReturn();
        long connId = ((Number) objectMapper.readTree(connRes.getResponse().getContentAsString()).get("id").asLong()).longValue();

        MvcResult subRes = mockMvc.perform(post("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + jwt(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":%d,"workflowId":%d,"eventType":"pull_request.closed",
                                 "config":{"repositoryFullName":"orynx/orynx"}}
                                """.formatted(connId, wfId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.signingSecret").isNotEmpty())
                .andReturn();
        var subJson = objectMapper.readTree(subRes.getResponse().getContentAsString());
        long subId = subJson.get("id").asLong();
        String subKey = subJson.get("subscriptionKey").asText();
        String initialSecret = subJson.get("signingSecret").asText();

        // GET list must NOT expose signingSecret
        mockMvc.perform(get("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + jwt(userId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].signingSecret").doesNotExist());

        // Safe test-event dry run produces 0 DB deliveries / 0 executions / 0 Kafka interactions
        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/connectors/subscriptions/" + subId + "/test")
                        .header("Authorization", "Bearer " + jwt(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.normalizedPayload.testEvent").value(true));
        verifyNoInteractions(kafkaProducer);
        assertThat(deliveryRepository.count()).isZero();
        assertThat(workflowExecutionRepository.count()).isZero();

        // Real signed GitHub webhook -> 202 ACCEPTED + execution created
        byte[] prBody = """
                {"action":"closed","repository":{"full_name":"orynx/orynx"},
                 "pull_request":{"id":5,"number":12,"title":"Ship P2","state":"closed","merged":true,"merged_at":"2026-12-16T12:00:00Z"}}
                """.getBytes(StandardCharsets.UTF_8);
        String sig1 = "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(initialSecret, prBody);

        mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-Hub-Signature-256", sig1)
                        .header("X-GitHub-Event", "pull_request")
                        .header("X-GitHub-Delivery", "gh-deliv-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(prBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.executionId").isNumber())
                .andExpect(jsonPath("$.duplicate").value(false));

        // Duplicate delivery -> 200 DUPLICATE, still 1 execution
        mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-Hub-Signature-256", sig1)
                        .header("X-GitHub-Event", "pull_request")
                        .header("X-GitHub-Delivery", "gh-deliv-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(prBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.duplicate").value(true));
        assertThat(workflowExecutionRepository.count()).isEqualTo(1);

        // Rotate secret -> old secret returns 401, new secret returns 202
        MvcResult rotRes = mockMvc.perform(post("/api/v1/connectors/subscriptions/" + subId + "/rotate-secret")
                        .header("Authorization", "Bearer " + jwt(userId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.signingSecret").isNotEmpty())
                .andReturn();
        String newSecret = objectMapper.readTree(rotRes.getResponse().getContentAsString()).get("signingSecret").asText();
        assertThat(newSecret).isNotEqualTo(initialSecret);

        mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-Hub-Signature-256", sig1)
                        .header("X-GitHub-Event", "pull_request")
                        .header("X-GitHub-Delivery", "gh-deliv-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(prBody))
                .andExpect(status().isUnauthorized());

        // Concurrent delivery with same X-GitHub-Delivery -> exactly 1 execution
        String sig2 = "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(newSecret, prBody);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch latch = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                latch.await();
                return mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                                .header("X-Hub-Signature-256", sig2)
                                .header("X-GitHub-Event", "pull_request")
                                .header("X-GitHub-Delivery", "gh-concurrent-3")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(prBody))
                        .andReturn().getResponse().getStatus();
            }));
        }
        latch.countDown();
        for (Future<Integer> f : futures) {
            assertThat(f.get(15, TimeUnit.SECONDS)).isIn(200, 202);
        }
        pool.shutdown();
        assertThat(workflowExecutionRepository.count()).isEqualTo(2);

        // Delivery history returns DISPATCHED entries with executionId linkage
        mockMvc.perform(get("/api/v1/connectors/subscriptions/" + subId + "/deliveries")
                        .header("Authorization", "Bearer " + jwt(userId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].status").value("DISPATCHED"))
                .andExpect(jsonPath("$.content[0].executionId").isNumber());
    }

    @Test
    void leaseRecovery_workerFencing_andPollingCoordinator_endToEnd() throws Exception {
        long userId = 303L;
        long wfId = createWorkflow(userId, "Gmail Polling Workflow");

        MvcResult connRes = mockMvc.perform(post("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + jwt(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"GMAIL","displayName":"ops@orynx.dev","externalAccountId":"ops@orynx.dev",
                                 "authType":"OAUTH2","credentials":{"accessToken":"valid-tok","refreshToken":"ref-tok"}}
                                """))
                .andExpect(status().isCreated()).andReturn();
        long connId = objectMapper.readTree(connRes.getResponse().getContentAsString()).get("id").asLong();

        MvcResult subRes = mockMvc.perform(post("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + jwt(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":%d,"workflowId":%d,"eventType":"gmail.message.received",
                                 "config":{"sender":"billing@vendor.com"},"pollIntervalSeconds":15}
                                """.formatted(connId, wfId)))
                .andExpect(status().isCreated()).andReturn();
        long subId = objectMapper.readTree(subRes.getResponse().getContentAsString()).get("id").asLong();

        gmailHandler.setHttpExecutor(req -> {
            HttpResponse<String> r = mock(HttpResponse.class);
            when(r.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
            when(r.statusCode()).thenReturn(200);
            if (req.uri().toString().contains("/messages?")) {
                when(r.body()).thenReturn("{\"messages\":[{\"id\":\"gmail-msg-1\"}]}");
            } else {
                when(r.body()).thenReturn("""
                        {"id":"gmail-msg-1","threadId":"th-1","snippet":"Invoice attached","labelIds":["INBOX"],
                         "payload":{"headers":[{"name":"From","value":"billing@vendor.com"},{"name":"Subject","value":"Invoice #42"}]}}
                        """);
            }
            return r;
        });

        int ingested = pollingCoordinator.pollOnce("test-poll-worker");
        assertThat(ingested).isEqualTo(1);
        assertThat(workflowExecutionRepository.count()).isEqualTo(1);

        // Make next_poll_at due again and poll -> 0 duplicates
        jdbcTemplate.update("UPDATE connector_subscriptions SET next_poll_at = NOW() - INTERVAL '1 minute' WHERE id = ?", subId);
        int secondIngest = pollingCoordinator.pollOnce("test-poll-worker-2");
        assertThat(secondIngest).isZero();
        assertThat(workflowExecutionRepository.count()).isEqualTo(1);

        // Simulate expired CLAIMED lease -> worker fencing + recovery
        ConnectorDelivery stale = ConnectorDelivery.builder()
                .subscriptionId(subId).userId(userId).provider(ConnectorProviderType.GMAIL)
                .eventType("gmail.message.received").externalEventId("gmail-crash-window-1")
                .status(ConnectorDeliveryStatus.CLAIMED)
                .normalizedPayloadJson("{\"provider\":\"GMAIL\",\"messageId\":\"gmail-crash-window-1\"}")
                .attemptCount(1).maxAttempts(3)
                .lockedBy("dead-worker").lockedUntil(Instant.now().minusSeconds(60))
                .nextAttemptAt(Instant.now().minusSeconds(60))
                .build();
        long staleId = deliveryRepository.saveAndFlush(stale).getId();

        // Wrong worker cannot markDispatched while dead-worker holds lease
        assertThat(deliveryStore.markDispatched(staleId, "wrong-worker", 999L)).isFalse();

        // Recovery worker reclaims expired lease and dispatches once
        int recovered = deliveryDispatcher.pollAndDispatchOnce("recovery-worker");
        assertThat(recovered).isEqualTo(1);
        assertThat(workflowExecutionRepository.count()).isEqualTo(2);

        // Stale dead-worker is now fenced out and cannot overwrite finalized state
        assertThat(deliveryStore.markDispatched(staleId, "dead-worker", 999L)).isFalse();
    }
}
