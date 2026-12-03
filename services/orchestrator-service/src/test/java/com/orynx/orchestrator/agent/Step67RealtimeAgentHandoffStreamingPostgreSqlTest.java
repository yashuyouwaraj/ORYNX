package com.orynx.orchestrator.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.dto.AgentMessageResponse;
import com.orynx.orchestrator.common.security.WebSocketAuthChannelInterceptor;
import com.orynx.orchestrator.common.security.WebSocketPrincipal;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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
        "orynx.hitl.timeout-scanner.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step67RealtimeAgentHandoffStreamingPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step67_test")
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
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private AgentMessageRepository agentMessageRepository;

    @Autowired
    private WebSocketAuthChannelInterceptor wsAuthInterceptor;

    @Autowired
    private OutboxWriter realOutboxWriter;

    @SpyBean
    private SimpMessagingTemplate messagingTemplate;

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
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Message<byte[]> stompFrame(StompCommand cmd, String destination, long userId) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(cmd);
        accessor.setDestination(destination);
        accessor.setSessionId("sess-" + userId);
        accessor.setUser(new WebSocketPrincipal(
                userId, "user" + userId + "@orynx.io",
                Instant.now().plusSeconds(3600),
                UUID.randomUUID().toString(),
                Instant.now()
        ));
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void stompSubscribeAuthorizesOwnerAndRejectsCrossTenantAndGlobalAgentMessageTopics() throws Exception {
        long ownerId = 6701L;
        long otherId = 6702L;

        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("s1");
        t1.setName("S1");
        t1.setTaskType("NOOP");
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("WS Auth WF");
        req.setGoal("Verify STOMP agent-messages authorization");
        req.setTasks(List.of(t1));
        Workflow wf = workflowService.createWorkflow(req, ownerId);

        MessageChannel channel = mock(MessageChannel.class);
        String wfTopic = "/topic/workflows/" + wf.getId() + "/agent-messages";

        // Owner allowed on workflow topic and personal user queue
        assertThat(wsAuthInterceptor.preSend(stompFrame(StompCommand.SUBSCRIBE, wfTopic, ownerId), channel))
                .isNotNull();
        assertThat(wsAuthInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "/user/queue/agent-messages", ownerId), channel))
                .isNotNull();

        // Cross-tenant rejected
        assertThatThrownBy(() -> wsAuthInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, wfTopic, otherId), channel))
                .isInstanceOf(MessageDeliveryException.class);

        // Global broadcast topic rejected
        assertThatThrownBy(() -> wsAuthInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "/topic/agent-messages", ownerId), channel))
                .isInstanceOf(MessageDeliveryException.class);

        // Client STOMP SEND rejected
        assertThatThrownBy(() -> wsAuthInterceptor.preSend(
                stompFrame(StompCommand.SEND, wfTopic, ownerId), channel))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void publishesSanitizedHandoffOnceAfterCommitAndSuppressesDuplicateAndRollback() throws Exception {
        long ownerId = 6703L;
        String ownerJwt = mintJwt(ownerId);

        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "stream-src",
                                "displayName", "Stream Src",
                                "role", "RESEARCHER"
                        ))))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "stream-dst",
                                "displayName", "Stream Dst",
                                "role", "REVIEWER"
                        ))))
                .andExpect(status().isCreated());

        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("src");
        t1.setName("Source");
        t1.setTaskType("NOOP");
        t1.setAgentKey("stream-src");

        CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
        t2.setTaskKey("dst");
        t2.setName("Dest");
        t2.setTaskType("NOOP");
        t2.setDependsOn(List.of("src"));
        t2.setAgentKey("stream-dst");

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("STOMP Handoff WF");
        req.setGoal("Verify post-commit STOMP streaming, sanitization, dedup, and rollback suppression");
        req.setTasks(List.of(t1, t2));

        Workflow wf = workflowService.createWorkflow(req, ownerId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);
        clearInvocations(messagingTemplate);

        TaskCompletedEvent completed = TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .taskKey("src")
                .taskName("Source")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-step67-src")
                .agentKey("stream-src")
                .outputJson("{\"summary\":\"done\",\"apiKey\":\"raw-secret-777\"}")
                .build();

        // 1. First delivery persists and publishes sanitized AgentMessageResponse once
        executionEventConsumer.consumeTaskCompleted(completed);

        String expectedTopic = "/topic/workflows/" + wf.getId() + "/agent-messages";
        ArgumentCaptor<Object> topicCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate, times(1)).convertAndSend(eq(expectedTopic), topicCaptor.capture());
        verify(messagingTemplate, times(1)).convertAndSendToUser(
                eq(String.valueOf(ownerId)), eq("/queue/agent-messages"), any(AgentMessageResponse.class));

        assertThat(topicCaptor.getValue()).isInstanceOf(AgentMessageResponse.class);
        AgentMessageResponse emitted = (AgentMessageResponse) topicCaptor.getValue();
        assertThat(emitted.getId()).isNotNull();
        assertThat(emitted.getWorkflowId()).isEqualTo(wf.getId());
        assertThat(emitted.getExecutionId()).isEqualTo(exec.getId());
        assertThat(emitted.getFromAgentKey()).isEqualTo("stream-src");
        assertThat(emitted.getToAgentKey()).isEqualTo("stream-dst");
        assertThat(emitted.getPayloadJson()).doesNotContain("raw-secret-777").contains("[REDACTED]");

        // 2. Duplicate/retry delivery must NOT emit a second STOMP event
        executionEventConsumer.consumeTaskCompleted(completed);
        verify(messagingTemplate, times(1)).convertAndSend(eq(expectedTopic), any(Object.class));
        verify(messagingTemplate, times(1)).convertAndSendToUser(
                eq(String.valueOf(ownerId)), eq("/queue/agent-messages"), any(AgentMessageResponse.class));

        // 3. Rolled-back transaction must NOT emit any STOMP event
        WorkflowExecutionResponse exec2 = workflowService.startExecution(wf.getId(), null, ownerId);
        clearInvocations(messagingTemplate);

        OutboxWriter failingWriter = mock(OutboxWriter.class);
        when(failingWriter.isWriteEnabled()).thenReturn(true);
        doThrow(new RuntimeException("simulated outbox rollback"))
                .when(failingWriter).enqueue(any(), any(), any(), any(), any(), any(), any(), any());

        Object targetConsumer = AopTestUtils.getTargetObject(executionEventConsumer);
        ReflectionTestUtils.setField(targetConsumer, "outboxWriter", failingWriter);
        try {
            assertThatThrownBy(() -> executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                    .workflowId(wf.getId())
                    .executionId(exec2.getId())
                    .workflowName(wf.getName())
                    .taskKey("src")
                    .taskName("Source")
                    .executionOrder(1)
                    .success(true)
                    .attempts(1)
                    .generation(exec2.getExecutionGeneration())
                    .eventId("evt-step67-rollback")
                    .agentKey("stream-src")
                    .build()))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("simulated outbox rollback");
        } finally {
            ReflectionTestUtils.setField(targetConsumer, "outboxWriter", realOutboxWriter);
        }

        assertThat(agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(exec2.getId(), wf.getId(), ownerId))
                .isEmpty();
        verify(messagingTemplate, never()).convertAndSend(eq(expectedTopic), any(Object.class));
        verify(messagingTemplate, never()).convertAndSendToUser(
                eq(String.valueOf(ownerId)), eq("/queue/agent-messages"), any(Object.class));
    }
}
