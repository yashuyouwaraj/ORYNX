package com.orynx.orchestrator.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.connector.*;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.kafka.KafkaProducer;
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
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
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
        "orynx.hitl.timeout-scanner.enabled=false",
        "orynx.internal.service-auth-token=test-internal-token",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class CrossPhaseRuntimeValidationPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_cross_phase_test")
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
    @Autowired private WorkflowTaskRepository workflowTaskRepository;
    @Autowired private WorkflowExecutionRepository workflowExecutionRepository;
    @Autowired private HumanWaitRepository humanWaitRepository;
    @Autowired private HumanWaitService humanWaitService;
    @Autowired private ConnectorConnectionRepository connectionRepository;
    @Autowired private ConnectorSubscriptionRepository subscriptionRepository;
    @Autowired private ConnectorDeliveryRepository deliveryRepository;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper mapper = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @AfterEach
    void tearDown() {
        UserContext.clear();
        humanWaitRepository.deleteAll();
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
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Cross-phase E2E validation");
        CreateWorkflowTaskRequest t = new CreateWorkflowTaskRequest();
        t.setTaskKey("t1");
        t.setName("Noop");
        t.setTaskType("NOOP");
        t.setExecutionOrder(1);
        t.setConfig(Map.of());
        req.setTasks(List.of(t));
        return workflowService.createWorkflow(req, userId).getId();
    }

    private static String hmacSha256Hex(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void e2e3And9_githubIngressToWorkflowA_toChainedWorkflowB_withCycleAndDepthGuards() throws Exception {
        long userId = 301L;
        String token = jwt(userId);
        Long wfA = createWorkflow(userId, "Workflow A (GitHub Entry)");
        Long wfB = createWorkflow(userId, "Workflow B (Child)");

        // 1. Create GitHub connection
        MvcResult connRes = mockMvc.perform(post("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\"GITHUB\",\"displayName\":\"Acme GitHub\",\"externalAccountId\":\"9988\",\"authType\":\"GITHUB_APP\",\"credentials\":{\"installationId\":\"9988\"}}"))
                .andExpect(status().isCreated())
                .andReturn();
        Map<String, Object> connMap = mapper.readValue(connRes.getResponse().getContentAsString(), MAP_TYPE);
        long connId = ((Number) connMap.get("id")).longValue();

        // 2. Create GitHub issues.opened subscription
        MvcResult subRes = mockMvc.perform(post("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":%d,"workflowId":%d,"eventType":"issues.opened"}
                                """.formatted(connId, wfA)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.signingSecret").isString())
                .andReturn();
        Map<String, Object> subMap = mapper.readValue(subRes.getResponse().getContentAsString(), MAP_TYPE);
        String subKey = (String) subMap.get("subscriptionKey");
        String secret = (String) subMap.get("signingSecret");

        byte[] ghBody = """
                {"action":"opened","issue":{"number":42,"title":"Bug report"},"repository":{"full_name":"acme/orynx"}}
                """.trim().getBytes(StandardCharsets.UTF_8);

        // 3. Invalid HMAC rejected
        mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-GitHub-Event", "issues")
                        .header("X-GitHub-Delivery", "deliv-100")
                        .header("X-Hub-Signature-256", "sha256=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ghBody))
                .andExpect(status().isUnauthorized());

        // 4. Valid HMAC accepted -> Execution A created with CONNECTOR_EVENT provenance
        String validSig = "sha256=" + hmacSha256Hex(secret, ghBody);
        MvcResult ingRes = mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-GitHub-Event", "issues")
                        .header("X-GitHub-Delivery", "deliv-100")
                        .header("X-Hub-Signature-256", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ghBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"))
                .andExpect(jsonPath("$.executionId").isNumber())
                .andReturn();
        long execAId = ((Number) mapper.readValue(ingRes.getResponse().getContentAsString(), MAP_TYPE).get("executionId")).longValue();

        WorkflowExecution execA = workflowExecutionRepository.findById(execAId).orElseThrow();
        assertThat(execA.getTriggerSource()).isEqualTo("CONNECTOR_GITHUB");

        // 5. Duplicate X-GitHub-Delivery returns DUPLICATE with same executionId
        mockMvc.perform(post("/api/v1/connectors/ingress/github/" + subKey)
                        .header("X-GitHub-Event", "issues")
                        .header("X-GitHub-Delivery", "deliv-100")
                        .header("X-Hub-Signature-256", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ghBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.executionId").value(execAId));

        // 6. CALL_WORKFLOW from Execution A -> Workflow B creates linked Child Execution B (chainDepth=1)
        MvcResult callRes = mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + wfB + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", String.valueOf(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"parentExecutionId":%d,"input":{"issueNumber":42},"idempotencyKey":"call-wf:%d:cw1"}
                                """.formatted(execAId, execAId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parentExecutionId").value(execAId))
                .andExpect(jsonPath("$.chainDepth").value(1))
                .andReturn();
        long execBId = ((Number) mapper.readValue(callRes.getResponse().getContentAsString(), MAP_TYPE).get("childExecutionId")).longValue();

        WorkflowExecution execB = workflowExecutionRepository.findById(execBId).orElseThrow();
        assertThat(execB.getParentExecutionId()).isEqualTo(execAId);
        assertThat(execB.getChainDepth()).isEqualTo(1);
        assertThat(execB.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");

        // 7. Replay with same idempotencyKey returns same childExecutionId
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + wfB + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", String.valueOf(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"parentExecutionId":%d,"input":{"issueNumber":42},"idempotencyKey":"call-wf:%d:cw1"}
                                """.formatted(execAId, execAId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.childExecutionId").value(execBId));

        // 8. Indirect cycle B -> A is rejected (400 Bad Request)
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + wfA + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", String.valueOf(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"parentExecutionId":%d,"idempotencyKey":"call-wf:cycle"}
                                """.formatted(execBId)))
                .andExpect(status().isBadRequest());

        // 9. Chain depth >= 5 is rejected (400 Bad Request)
        execB.setChainDepth(5);
        workflowExecutionRepository.saveAndFlush(execB);
        Long wfC = createWorkflow(userId, "Workflow C");
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + wfC + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", String.valueOf(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"parentExecutionId":%d,"idempotencyKey":"call-wf:depth-cap"}
                                """.formatted(execBId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void e2e4_slackChallengeReplayTenantIsolationAndSecretHygiene() throws Exception {
        long userA = 401L;
        long userB = 402L;
        String tokenA = jwt(userA);
        String tokenB = jwt(userB);
        Long wfA = createWorkflow(userA, "Slack Workflow");

        MvcResult connRes = mockMvc.perform(post("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\"SLACK\",\"displayName\":\"Workspace A\",\"externalAccountId\":\"T123\",\"authType\":\"SIGNING_SECRET\",\"credentials\":{\"teamId\":\"T123\",\"botToken\":\"xoxb-secret-999\"}}"))
                .andExpect(status().isCreated())
                .andReturn();
        long connId = ((Number) mapper.readValue(connRes.getResponse().getContentAsString(), MAP_TYPE).get("id")).longValue();

        MvcResult subRes = mockMvc.perform(post("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":%d,"workflowId":%d,"eventType":"slack.message.received"}
                                """.formatted(connId, wfA)))
                .andExpect(status().isCreated())
                .andReturn();
        Map<String, Object> subMap = mapper.readValue(subRes.getResponse().getContentAsString(), MAP_TYPE);
        long subId = ((Number) subMap.get("id")).longValue();
        String subKey = (String) subMap.get("subscriptionKey");
        String secret = (String) subMap.get("signingSecret");

        // 1. Slack URL verification challenge
        byte[] challengeBody = "{\"type\":\"url_verification\",\"challenge\":\"ch_999\"}".getBytes(StandardCharsets.UTF_8);
        String tsNow = String.valueOf(Instant.now().getEpochSecond());
        String challengeSig = "v0=" + hmacSha256Hex(secret, ("v0:" + tsNow + ":" + new String(challengeBody, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/v1/connectors/ingress/slack/" + subKey)
                        .header("X-Slack-Request-Timestamp", tsNow)
                        .header("X-Slack-Signature", challengeSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(challengeBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challenge").value("ch_999"));

        // 2. Stale timestamp (> 5 min) rejected as replay
        byte[] msgBody = "{\"type\":\"event_callback\",\"event_id\":\"Ev_1\",\"event\":{\"type\":\"message\",\"text\":\"hello\"}}".getBytes(StandardCharsets.UTF_8);
        String staleTs = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());
        String staleSig = "v0=" + hmacSha256Hex(secret, ("v0:" + staleTs + ":" + new String(msgBody, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/v1/connectors/ingress/slack/" + subKey)
                        .header("X-Slack-Request-Timestamp", staleTs)
                        .header("X-Slack-Signature", staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(msgBody))
                .andExpect(status().isUnauthorized());

        // 3. Valid Slack message accepted & duplicate event_id deduplicated
        String validSig = "v0=" + hmacSha256Hex(secret, ("v0:" + tsNow + ":" + new String(msgBody, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/v1/connectors/ingress/slack/" + subKey)
                        .header("X-Slack-Request-Timestamp", tsNow)
                        .header("X-Slack-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(msgBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("DISPATCHED"));

        mockMvc.perform(post("/api/v1/connectors/ingress/slack/" + subKey)
                        .header("X-Slack-Request-Timestamp", tsNow)
                        .header("X-Slack-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(msgBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        // 4. Tenant isolation: User B cannot access User A's subscription deliveries or delete User A's connection
        mockMvc.perform(get("/api/v1/connectors/subscriptions/" + subId + "/deliveries")
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v1/connectors/connections/" + connId)
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());

        // 5. Secret hygiene: list endpoints never expose secret material
        String listConnsJson = mockMvc.perform(get("/api/v1/connectors/connections")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(listConnsJson).doesNotContain("xoxb-secret-999").doesNotContain("credentialsCiphertext");

        String listSubsJson = mockMvc.perform(get("/api/v1/connectors/subscriptions")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(listSubsJson).doesNotContain(secret).doesNotContain("signingSecretCiphertext");
    }

    @Test
    void e2e8_durableWaitExpiry_transitionsToSignalledOnceWithoutDuplicateResume() {
        long userId = 505L;
        Long wfId = createWorkflow(userId, "Durable Wait Resume WF");
        var exec = workflowService.startTriggeredExecution(
                wfId, new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(),
                userId, false, "wait-e2e-1", "MANUAL");
        WorkflowExecution execEntity = workflowExecutionRepository.findById(exec.getId()).orElseThrow();
        execEntity.setStatus(WorkflowStatus.PAUSED);
        workflowExecutionRepository.saveAndFlush(execEntity);

        long pastMs = System.currentTimeMillis() - 2_000L;
        HumanWait wait = humanWaitRepository.saveAndFlush(HumanWait.builder()
                .userId(userId)
                .workflowId(wfId)
                .executionId(exec.getId())
                .taskKey("step1")
                .waitType(HumanWaitType.SIGNAL)
                .prompt("Wait 30s")
                .expectedSignalName("timer_wait_step1")
                .status(HumanWaitStatus.PENDING)
                .expiresAt(pastMs)
                .resumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED)
                .createdAt(pastMs - 5_000L)
                .updatedAt(pastMs - 5_000L)
                .build());

        assertThat(humanWaitService.expireTimedOutWaits(System.currentTimeMillis(), 10)).isEqualTo(1);
        assertThat(humanWaitService.expireTimedOutWaits(System.currentTimeMillis(), 10)).isEqualTo(0);

        HumanWait updated = humanWaitRepository.findById(wait.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(HumanWaitStatus.SIGNALLED);
        assertThat(updated.getResumeDispatchStatus()).isEqualTo(ResumeDispatchStatus.DISPATCHED);
    }
}
