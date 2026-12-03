package com.orynx.orchestrator.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRelay;
import com.orynx.orchestrator.outbox.OrchestratorOutboxStore;
import com.orynx.orchestrator.outbox.OutboxProperties;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.event.ExecutionEvent;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 71: PostgreSQL 17 Testcontainers verification for the full outbox -> Kafka AgentMessageEvent
 * -> AgentMessageEventConsumer -> execution_events timeline pipeline, including idempotent
 * PostgreSQL ON CONFLICT deduplication and tenant-isolated timeline API visibility.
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
        "orynx.hitl.timeout-scanner.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step71AgentMessageTimelinePostgreSqlTest {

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

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("orynx_step71_test")
            .withUsername("orynx_test")
            .withPassword("orynx_test_pw");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("orynx.jwt.public-key-pem", () -> toPublicPem(RSA_KEY_PAIR));
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @MockBean
    private KafkaProducer kafkaProducer;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private AgentMessageEventConsumer agentMessageEventConsumer;

    @Autowired
    private ExecutionEventRepository executionEventRepository;

    @Autowired
    private OrchestratorOutboxStore outboxStore;

    @Autowired
    private OutboxProperties outboxProperties;

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String toPublicPem(KeyPair kp) {
        String b64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + b64 + "\n-----END PUBLIC KEY-----";
    }

    private String issueJwt(long userId, String email) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject(email)
                .claim("userId", userId)
                .claim("role", "USER")
                .setId(UUID.randomUUID().toString())
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    @SuppressWarnings("unchecked")
    void outboxAgentMessageDispatchesToConsumerAndPersistsSingleTenantIsolatedTimelineEvent() throws Exception {
        long ownerId = 7101L;
        long otherUserId = 7102L;
        String ownerJwt = issueJwt(ownerId, "step71-owner@orynx.dev");
        String otherJwt = issueJwt(otherUserId, "step71-other@orynx.dev");

        // 1. Register two agents for owner
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"researcher-71\",\"displayName\":\"Researcher 71\",\"role\":\"RESEARCHER\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"reviewer-71\",\"displayName\":\"Reviewer 71\",\"role\":\"REVIEWER\"}"))
                .andExpect(status().isCreated());

        // 2. Create 2-task DAG workflow assigning both agents
        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName("Step71 Handoff Timeline Workflow");
        createReq.setGoal("Verify outbox -> Kafka -> timeline handoff persistence");
        createReq.setTasks(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("step1").name("Research").taskType("NOOP")
                        .agentKey("researcher-71").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder()
                        .taskKey("step2").name("Review").taskType("NOOP")
                        .agentKey("reviewer-71").dependsOn(List.of("step1")).build()
        ));

        String wfBody = mockMvc.perform(post("/api/v1/workflows")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long workflowId = objectMapper.readTree(wfBody).get("id").asLong();

        // 3. Start execution
        String execBody = mockMvc.perform(post("/api/v1/workflows/" + workflowId + "/executions")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        WorkflowExecutionResponse execResp = objectMapper.readValue(execBody, WorkflowExecutionResponse.class);
        long executionId = execResp.getId();
        WorkflowExecution exec = workflowExecutionRepository.findById(executionId).orElseThrow();
        Workflow wf = workflowRepository.findById(workflowId).orElseThrow();

        // 4. Complete step1 -> emits durable agent_messages + outbox AgentMessageEvent
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .eventId("tc-step71-" + UUID.randomUUID())
                .workflowId(workflowId)
                .executionId(executionId)
                .generation(exec.getExecutionGeneration())
                .taskKey("step1")
                .taskName("Research")
                .workflowName(wf.getName())
                .success(true)
                .outputJson("{\"finding\":\"verified\"}")
                .agentKey("researcher-71")
                .build());

        // 5. Relay outbox events and capture the AgentMessageEvent sent to topic "agent-messages"
        KafkaTemplate<String, Object> relayKafka = mock(KafkaTemplate.class);
        ArgumentCaptor<ProducerRecord<String, Object>> recordCaptor = ArgumentCaptor.forClass(ProducerRecord.class);
        when(relayKafka.send(recordCaptor.capture())).thenReturn(CompletableFuture.completedFuture(null));

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                outboxStore, relayKafka, outboxProperties, objectMapper, null
        );
        relay.processSingleBatch(50);

        ProducerRecord<String, Object> dispatchedRecord = recordCaptor.getAllValues().stream()
                .filter(r -> AgentMessageEvent.TOPIC.equals(r.topic()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected outbox relay to dispatch AgentMessageEvent to agent-messages"));
        assertThat(dispatchedRecord.value()).isInstanceOf(AgentMessageEvent.class);
        AgentMessageEvent handoffEvent = (AgentMessageEvent) dispatchedRecord.value();

        // 6. Deliver to AgentMessageEventConsumer twice -> PostgreSQL ON CONFLICT guarantees 1 timeline row
        agentMessageEventConsumer.consumeAgentMessage(handoffEvent);
        agentMessageEventConsumer.consumeAgentMessage(handoffEvent);

        List<ExecutionEvent> handoffRows = executionEventRepository
                .findByWorkflowIdOrderByTimestampDesc(workflowId).stream()
                .filter(e -> AgentMessageEventConsumer.EVENT_TYPE_AGENT_HANDOFF.equals(e.getEventType()))
                .toList();
        assertThat(handoffRows).hasSize(1);
        ExecutionEvent row = handoffRows.get(0);
        assertThat(row.getExecutionId()).isEqualTo(executionId);
        assertThat(row.getActorType()).isEqualTo("AGENT");
        assertThat(row.getActorId()).isEqualTo("agent:researcher-71");
        assertThat(row.getPreviousState()).isEqualTo("researcher-71");
        assertThat(row.getNewState()).isEqualTo("reviewer-71");

        // 7. Cross-tenant AgentMessageEvent is rejected and does not write to execution_events
        AgentMessageEvent spoofed = AgentMessageEvent.builder()
                .eventId("evt-spoofed")
                .userId(otherUserId)
                .workflowId(workflowId)
                .executionId(executionId)
                .generation(1L)
                .fromAgentKey("researcher-71")
                .toAgentKey("reviewer-71")
                .sourceTaskKey("step1")
                .targetTaskKey("step2")
                .messageType("HANDOFF")
                .idempotencyKey("exec:" + executionId + ":gen:1:spoofed")
                .timestamp(System.currentTimeMillis())
                .build();
        assertThatThrownBy(() -> agentMessageEventConsumer.consumeAgentMessage(spoofed))
                .isInstanceOf(MessageConversionException.class);

        // 8. Owner sees AGENT_HANDOFF in cursor timeline API; cross-tenant user gets 404
        mockMvc.perform(get("/api/v1/timeline/" + workflowId + "/events")
                        .param("eventType", "AGENT_HANDOFF")
                        .header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].eventType").value("AGENT_HANDOFF"))
                .andExpect(jsonPath("$.content[0].previousState").value("researcher-71"))
                .andExpect(jsonPath("$.content[0].newState").value("reviewer-71"));

        mockMvc.perform(get("/api/v1/timeline/" + workflowId + "/events")
                        .param("eventType", "AGENT_HANDOFF")
                        .header("Authorization", "Bearer " + otherJwt))
                .andExpect(status().isNotFound());
    }
}
