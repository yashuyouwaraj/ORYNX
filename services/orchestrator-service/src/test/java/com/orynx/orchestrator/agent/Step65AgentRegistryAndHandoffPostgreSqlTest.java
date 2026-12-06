package com.orynx.orchestrator.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.capability.Capability;
import com.orynx.orchestrator.capability.CapabilityRepository;
import com.orynx.orchestrator.capability.CapabilityStatus;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.TaskStartedEvent;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRelay;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.outbox.OrchestratorOutboxStore;
import com.orynx.orchestrator.outbox.OutboxProperties;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.version.WorkflowVersion;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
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
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 65: PostgreSQL 17 Testcontainers verification for Agent Registry CRUD, ownership isolation,
 * capability allowlist enforcement, disabled-agent rejection, DAG agentKey persistence/propagation,
 * atomic agent_messages + outbox handoff emission, duplicate delivery idempotency, and backward
 * compatibility for workflows without agent assignments.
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
class Step65AgentRegistryAndHandoffPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step65_test")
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
    private CapabilityRepository capabilityRepository;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private WorkflowVersionRepository workflowVersionRepository;

    @Autowired
    private AgentMessageRepository agentMessageRepository;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private OrchestratorOutboxStore outboxStore;

    @Autowired
    private OutboxWriter realOutboxWriter;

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
    void agentCrudConflictOwnershipIsolationAndCapabilityAllowlist() throws Exception {
        long ownerA = 6501L;
        long ownerB = 6502L;
        String jwtA = mintJwt(ownerA);
        String jwtB = mintJwt(ownerB);

        long now = System.currentTimeMillis();
        capabilityRepository.saveAndFlush(Capability.builder()
                .capabilityKey("cap.echo.allowed")
                .version("1.0.0")
                .displayName("Allowed Echo")
                .category("UTILITY")
                .executionType("ECHO")
                .status(CapabilityStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());
        capabilityRepository.saveAndFlush(Capability.builder()
                .capabilityKey("cap.http.restricted")
                .version("1.0.0")
                .displayName("Restricted HTTP")
                .category("HTTP")
                .executionType("HTTP_CALL")
                .status(CapabilityStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // Unknown capability rejected (400)
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "bad-cap-agent",
                                "displayName", "Bad Cap",
                                "role", "EXECUTOR",
                                "allowedCapabilities", List.of("cap.does.not.exist")
                        ))))
                .andExpect(status().isBadRequest());

        // Sensitive metadata rejected (400) — top-level and nested inside lists
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "secret-meta-agent",
                                "displayName", "Secret Meta",
                                "role", "EXECUTOR",
                                "metadata", Map.of("apiKey", "plain-secret")
                        ))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "nested-secret-meta-agent",
                                "displayName", "Nested Secret Meta",
                                "role", "EXECUTOR",
                                "metadata", Map.of("endpoints", List.of(Map.of("apiKey", "raw-secret")))
                        ))))
                .andExpect(status().isBadRequest());

        // Create valid agent (201)
        MvcResult createRes = mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "researcher",
                                "displayName", "Research Agent",
                                "role", "RESEARCHER",
                                "allowedCapabilities", List.of("cap.echo.allowed"),
                                "metadata", Map.of("team", "platform")
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.agentKey").value("researcher"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.allowedCapabilities[0]").value("cap.echo.allowed"))
                .andReturn();
        long agentId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // Duplicate (userId, agentKey) -> 409 Conflict
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "researcher",
                                "displayName", "Dup",
                                "role", "RESEARCHER"
                        ))))
                .andExpect(status().isConflict());

        // Cross-tenant isolation: user B gets 404 on GET/PATCH/DELETE and can reuse same agentKey
        mockMvc.perform(get("/api/v1/agents/" + agentId).header("Authorization", jwtB))
                .andExpect(status().isNotFound());
        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", jwtB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("displayName", "Hijacked"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v1/agents/" + agentId).header("Authorization", jwtB))
                .andExpect(status().isNotFound());

        // Workflow binding disallowed capability fails validation
        CreateWorkflowTaskRequest disallowedCapTask = new CreateWorkflowTaskRequest();
        disallowedCapTask.setTaskKey("step1");
        disallowedCapTask.setName("Disallowed Cap");
        disallowedCapTask.setTaskType("ECHO");
        disallowedCapTask.setAgentKey("researcher");
        disallowedCapTask.setConfig(Map.of("capabilityKey", "cap.http.restricted"));

        CreateWorkflowRequest disallowedWf = new CreateWorkflowRequest();
        disallowedWf.setName("Disallowed Cap WF");
        disallowedWf.setGoal("Test capability allowlist");
        disallowedWf.setTasks(List.of(disallowedCapTask));
        assertThatThrownBy(() -> workflowService.createWorkflow(disallowedWf, ownerA))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("not authorized to use capability");

        // Disable agent via PATCH -> workflow creation rejected
        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "DISABLED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));

        CreateWorkflowTaskRequest disabledAgentTask = new CreateWorkflowTaskRequest();
        disabledAgentTask.setTaskKey("step1");
        disabledAgentTask.setName("Disabled Agent Task");
        disabledAgentTask.setTaskType("NOOP");
        disabledAgentTask.setAgentKey("researcher");
        CreateWorkflowRequest disabledWf = new CreateWorkflowRequest();
        disabledWf.setName("Disabled Agent WF");
        disabledWf.setGoal("Test disabled agent rejection");
        disabledWf.setTasks(List.of(disabledAgentTask));
        assertThatThrownBy(() -> workflowService.createWorkflow(disabledWf, ownerA))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("DISABLED");

        // Unreferenced agent can be deleted cleanly (204)
        mockMvc.perform(delete("/api/v1/agents/" + agentId).header("Authorization", jwtA))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/agents/" + agentId).header("Authorization", jwtA))
                .andExpect(status().isNotFound());
    }

    @Test
    void twoAgentDagPersistsPropagatesAndEmitsIdempotentAtomicHandoff() throws Exception {
        long ownerId = 6503L;
        long otherUserId = 6504L;
        String ownerJwt = mintJwt(ownerId);
        String otherJwt = mintJwt(otherUserId);

        // Register two active agents
        MvcResult researcherRes = mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "agent-researcher",
                                "displayName", "Researcher",
                                "role", "RESEARCHER"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long researcherId = objectMapper.readTree(researcherRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "agent-reviewer",
                                "displayName", "Reviewer",
                                "role", "REVIEWER"
                        ))))
                .andExpect(status().isCreated());

        // Create 3-node DAG: research (agent-researcher) -> review (agent-reviewer) -> cleanup (unassigned)
        CreateWorkflowTaskRequest research = new CreateWorkflowTaskRequest();
        research.setTaskKey("research");
        research.setName("Research Findings");
        research.setTaskType("ECHO");
        research.setAgentKey("agent-researcher");
        research.setConfig(Map.of("topic", "phase2"));

        CreateWorkflowTaskRequest review = new CreateWorkflowTaskRequest();
        review.setTaskKey("review");
        review.setName("Review Findings");
        review.setTaskType("ECHO");
        review.setDependsOn(List.of("research"));
        review.setAgentKey("agent-reviewer");
        review.setConfig(Map.of("summary", "{{tasks.research.output.topic}}"));

        CreateWorkflowTaskRequest cleanup = new CreateWorkflowTaskRequest();
        cleanup.setTaskKey("cleanup");
        cleanup.setName("Unassigned Cleanup");
        cleanup.setTaskType("NOOP");
        cleanup.setDependsOn(List.of("review"));

        CreateWorkflowRequest wfReq = new CreateWorkflowRequest();
        wfReq.setName("Step65 Multi-Agent DAG");
        wfReq.setGoal("Verify agentKey propagation and durable handoffs");
        wfReq.setTasks(List.of(research, review, cleanup));

        Workflow wf = workflowService.createWorkflow(wfReq, ownerId);

        // Referenced agent cannot be hard-deleted (409 Conflict)
        mockMvc.perform(delete("/api/v1/agents/" + researcherId).header("Authorization", ownerJwt))
                .andExpect(status().isConflict());

        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);
        Long executionId = exec.getId();

        // Verify agentKey persisted on workflow_execution_tasks
        WorkflowExecutionTask researchExecTask = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "research").orElseThrow();
        WorkflowExecutionTask reviewExecTask = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "review").orElseThrow();
        WorkflowExecutionTask cleanupExecTask = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "cleanup").orElseThrow();
        assertThat(researchExecTask.getAgentKey()).isEqualTo("agent-researcher");
        assertThat(reviewExecTask.getAgentKey()).isEqualTo("agent-reviewer");
        assertThat(cleanupExecTask.getAgentKey()).isNull();

        // Verify agentKey propagated on WorkflowExecutionRequestEvent outbox payload
        OrchestratorOutboxEvent startOutbox = outboxRepository.findAll().stream()
                .filter(e -> "WorkflowExecutionRequestEvent".equals(e.getEventType())
                        && String.valueOf(wf.getId()).equals(e.getAggregateId()))
                .findFirst()
                .orElseThrow();
        JsonNode startPayload = objectMapper.readTree(startOutbox.getPayloadJson());
        assertThat(startPayload.path("tasks").toString()).contains("agent-researcher");
        assertThat(startPayload.path("tasks").toString()).contains("agent-reviewer");

        // Simulate task-started & task-completed for research
        executionEventConsumer.consumeTaskStarted(TaskStartedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("research")
                .taskName("Research Findings")
                .executionOrder(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-start-research")
                .agentKey("agent-researcher")
                .build());

        TaskCompletedEvent researchCompleted = TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("research")
                .taskName("Research Findings")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-done-research")
                .outputJson("{\"topic\":\"phase2\",\"token\":\"Bearer super-secret-jwt\"}")
                .agentKey("agent-researcher")
                .build();
        executionEventConsumer.consumeTaskCompleted(researchCompleted);

        // Duplicate delivery of research completion must NOT create duplicate handoff or outbox row
        executionEventConsumer.consumeTaskCompleted(researchCompleted);

        // Completing review (whose downstream cleanup is unassigned) must NOT emit a handoff
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("review")
                .taskName("Review Findings")
                .executionOrder(2)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-done-review")
                .outputJson("{\"approved\":true}")
                .agentKey("agent-reviewer")
                .build());

        // Exactly 1 durable agent_messages record persisted (research -> review)
        List<AgentMessage> messages = agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(executionId, wf.getId(), ownerId);
        assertThat(messages).hasSize(1);
        AgentMessage handoff = messages.get(0);
        assertThat(handoff.getFromAgentKey()).isEqualTo("agent-researcher");
        assertThat(handoff.getToAgentKey()).isEqualTo("agent-reviewer");
        assertThat(handoff.getSourceTaskKey()).isEqualTo("research");
        assertThat(handoff.getTargetTaskKey()).isEqualTo("review");
        assertThat(handoff.getMessageType()).isEqualTo(AgentMessage.TYPE_HANDOFF);
        assertThat(handoff.getPayloadJson()).doesNotContain("super-secret-jwt");

        // Exactly 1 AgentMessageEvent outbox row enqueued atomically, keyed by executionId,
        // with distinct AGENT_MESSAGE aggregateType/aggregateId to avoid blocking workflow control events
        List<OrchestratorOutboxEvent> agentOutbox = outboxRepository.findAll().stream()
                .filter(e -> AgentMessageEvent.EVENT_TYPE.equals(e.getEventType())
                        && String.valueOf(executionId).equals(e.getPartitionKey()))
                .toList();
        assertThat(agentOutbox).hasSize(1);
        assertThat(agentOutbox.get(0).getTopic()).isEqualTo(AgentMessageEvent.TOPIC);
        assertThat(agentOutbox.get(0).getPartitionKey()).isEqualTo(String.valueOf(executionId));
        assertThat(agentOutbox.get(0).getAggregateType()).isEqualTo(OutboxWriter.AGGREGATE_TYPE_AGENT_MESSAGE);
        assertThat(agentOutbox.get(0).getAggregateId()).isEqualTo("agent-exec:" + executionId);

        // Drain existing workflow outbox events or verify relay dispatches AgentMessageEvent with executionId key
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, Object> mockKafka = mock(KafkaTemplate.class);
        when(mockKafka.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        OutboxProperties relayProps = new OutboxProperties();
        relayProps.setRelayEnabled(true);
        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                outboxStore, mockKafka, relayProps, objectMapper, null);
        relay.processSingleBatch(20);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, Object>> recordCaptor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(mockKafka, org.mockito.Mockito.atLeastOnce()).send(recordCaptor.capture());
        ProducerRecord<String, Object> dispatchedAgentRecord = recordCaptor.getAllValues().stream()
                .filter(r -> AgentMessageEvent.TOPIC.equals(r.topic()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected relay to publish AgentMessageEvent to agent-messages"));
        assertThat(dispatchedAgentRecord.key()).isEqualTo(String.valueOf(executionId));
        assertThat(dispatchedAgentRecord.value()).isInstanceOf(AgentMessageEvent.class);
        AgentMessageEvent dispatchedPayload = (AgentMessageEvent) dispatchedAgentRecord.value();
        assertThat(dispatchedPayload.getFromAgentKey()).isEqualTo("agent-researcher");
        assertThat(dispatchedPayload.getToAgentKey()).isEqualTo("agent-reviewer");
        assertThat(dispatchedPayload.getSourceTaskKey()).isEqualTo("research");
        assertThat(dispatchedPayload.getTargetTaskKey()).isEqualTo("review");
        assertThat(dispatchedPayload.getExecutionId()).isEqualTo(executionId);

        // REST query returns handoff for owner (200) and 404 for another tenant
        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + executionId + "/agent-messages")
                        .header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].fromAgentKey").value("agent-researcher"))
                .andExpect(jsonPath("$[0].toAgentKey").value("agent-reviewer"));

        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + executionId + "/agent-messages")
                        .header("Authorization", otherJwt))
                .andExpect(status().isNotFound());
    }

    @Test
    void unassignedWorkflowRemainsBackwardCompatibleAndEmitsNoHandoffs() throws Exception {
        long ownerId = 6505L;
        String ownerJwt = mintJwt(ownerId);

        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("t1");
        t1.setName("Step 1");
        t1.setTaskType("NOOP");

        CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
        t2.setTaskKey("t2");
        t2.setName("Step 2");
        t2.setTaskType("NOOP");
        t2.setDependsOn(List.of("t1"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Unassigned Legacy WF");
        req.setGoal("Verify zero-agent workflow compatibility");
        req.setTasks(List.of(t1, t2));

        Workflow wf = workflowService.createWorkflow(req, ownerId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);

        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .taskKey("t1")
                .taskName("Step 1")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-unassigned-t1")
                .build());

        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + exec.getId() + "/agent-messages")
                        .header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void updateWorkflowPreservesAgentKeyInVersionAndLifecycleGatesEnforceActiveCapAuthorization() throws Exception {
        long ownerId = 6506L;
        String ownerJwt = mintJwt(ownerId);

        long now = System.currentTimeMillis();
        capabilityRepository.saveAndFlush(Capability.builder()
                .capabilityKey("cap.gate.echo")
                .version("1.0.0")
                .displayName("Gate Echo")
                .category("UTILITY")
                .executionType("ECHO")
                .status(CapabilityStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());
        capabilityRepository.saveAndFlush(Capability.builder()
                .capabilityKey("cap.gate.other")
                .version("1.0.0")
                .displayName("Gate Other")
                .category("UTILITY")
                .executionType("ECHO")
                .status(CapabilityStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());

        MvcResult agentRes = mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "agent-v2",
                                "displayName", "Versioned Agent",
                                "role", "EXECUTOR",
                                "allowedCapabilities", List.of("cap.gate.echo")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long agentId = objectMapper.readTree(agentRes.getResponse().getContentAsString()).get("id").asLong();

        // Create v1 without agentKey
        CreateWorkflowTaskRequest v1Task = new CreateWorkflowTaskRequest();
        v1Task.setTaskKey("step1");
        v1Task.setName("Step 1");
        v1Task.setTaskType("ECHO");
        v1Task.setConfig(Map.of("capabilityKey", "cap.gate.echo"));

        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName("Versioned Agent WF");
        createReq.setGoal("Verify updateWorkflow preserves agentKey and start/retry enforce authorization");
        createReq.setTasks(List.of(v1Task));
        Workflow wf = workflowService.createWorkflow(createReq, ownerId);

        // Update to v2 assigning agentKey="agent-v2"
        CreateWorkflowTaskRequest v2Task = new CreateWorkflowTaskRequest();
        v2Task.setTaskKey("step1");
        v2Task.setName("Step 1 Updated");
        v2Task.setTaskType("ECHO");
        v2Task.setAgentKey("agent-v2");
        v2Task.setConfig(Map.of("capabilityKey", "cap.gate.echo"));

        UpdateWorkflowRequest updateReq = new UpdateWorkflowRequest();
        updateReq.setName("Versioned Agent WF v2");
        updateReq.setGoal("Updated with agentKey");
        updateReq.setExpectedVersion(1);
        updateReq.setTasks(List.of(v2Task));
        workflowService.updateWorkflow(wf.getId(), updateReq, ownerId);

        WorkflowVersion v2 = workflowVersionRepository
                .findByWorkflowIdAndVersionNumber(wf.getId(), 2).orElseThrow();
        assertThat(v2.getDefinitionJson()).contains("\"agentKey\":\"agent-v2\"");

        // Disable agent -> startWorkflow & startExecution must reject BEFORE mutating workflow or creating execution
        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "DISABLED"))))
                .andExpect(status().isOk());

        assertThatThrownBy(() -> workflowService.startWorkflow(wf.getId(), ownerId))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("DISABLED");
        assertThat(workflowRepository.findById(wf.getId()).orElseThrow().getStatus()).isEqualTo(WorkflowStatus.CREATED);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();

        assertThatThrownBy(() -> workflowService.startExecution(wf.getId(), null, ownerId))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("DISABLED");
        assertThat(workflowRepository.findById(wf.getId()).orElseThrow().getStatus()).isEqualTo(WorkflowStatus.CREATED);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();

        // Re-enable agent, revoke required capability -> startExecution must reject
        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "status", "ACTIVE",
                                "allowedCapabilities", List.of("cap.gate.other")
                        ))))
                .andExpect(status().isOk());

        assertThatThrownBy(() -> workflowService.startExecution(wf.getId(), null, ownerId))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("not authorized");

        // Restore capability, start execution, mark FAILED, disable agent -> retryWorkflow must reject
        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "allowedCapabilities", List.of("cap.gate.echo")
                        ))))
                .andExpect(status().isOk());

        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);
        WorkflowExecutionTask execTask = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(exec.getId(), "step1").orElseThrow();
        assertThat(execTask.getAgentKey()).isEqualTo("agent-v2");

        Workflow runningWf = workflowRepository.findById(wf.getId()).orElseThrow();
        runningWf.setStatus(WorkflowStatus.FAILED);
        workflowRepository.saveAndFlush(runningWf);
        WorkflowExecution runningExec = workflowExecutionRepository.findById(exec.getId()).orElseThrow();
        runningExec.setStatus(WorkflowStatus.FAILED);
        workflowExecutionRepository.saveAndFlush(runningExec);

        mockMvc.perform(patch("/api/v1/agents/" + agentId)
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "DISABLED"))))
                .andExpect(status().isOk());

        assertThatThrownBy(() -> workflowService.retryWorkflow(wf.getId(), ownerId))
                .isInstanceOf(AgentValidationException.class)
                .hasMessageContaining("DISABLED");
        assertThat(workflowRepository.findById(wf.getId()).orElseThrow().getStatus()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).hasSize(1);
    }

    @Test
    void outboxEnqueueFailureRollsBackAgentMessageInsertAtomically() throws Exception {
        long ownerId = 6507L;
        String ownerJwt = mintJwt(ownerId);

        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "rollback-src",
                                "displayName", "Rollback Src",
                                "role", "RESEARCHER"
                        ))))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "rollback-dst",
                                "displayName", "Rollback Dst",
                                "role", "REVIEWER"
                        ))))
                .andExpect(status().isCreated());

        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("src");
        t1.setName("Source");
        t1.setTaskType("NOOP");
        t1.setAgentKey("rollback-src");

        CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
        t2.setTaskKey("dst");
        t2.setName("Dest");
        t2.setTaskType("NOOP");
        t2.setDependsOn(List.of("src"));
        t2.setAgentKey("rollback-dst");

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Rollback Atomicity WF");
        req.setGoal("Verify agent_messages rolls back if outbox enqueue fails");
        req.setTasks(List.of(t1, t2));

        Workflow wf = workflowService.createWorkflow(req, ownerId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);

        OutboxWriter failingWriter = mock(OutboxWriter.class);
        when(failingWriter.isWriteEnabled()).thenReturn(true);
        doThrow(new RuntimeException("simulated outbox failure"))
                .when(failingWriter).enqueue(any(), any(), any(), any(), any(), any(), any(), any());

        Object targetConsumer = AopTestUtils.getTargetObject(executionEventConsumer);
        ReflectionTestUtils.setField(targetConsumer, "outboxWriter", failingWriter);
        try {
            assertThatThrownBy(() -> executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                    .workflowId(wf.getId())
                    .executionId(exec.getId())
                    .workflowName(wf.getName())
                    .taskKey("src")
                    .taskName("Source")
                    .executionOrder(1)
                    .success(true)
                    .attempts(1)
                    .generation(exec.getExecutionGeneration())
                    .eventId("evt-rollback-src")
                    .agentKey("rollback-src")
                    .build()))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("simulated outbox failure");
        } finally {
            ReflectionTestUtils.setField(targetConsumer, "outboxWriter", realOutboxWriter);
        }

        // Confirm agent_messages insert was rolled back atomically with the failed outbox enqueue
        assertThat(agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(exec.getId(), wf.getId(), ownerId))
                .isEmpty();
    }

    @Test
    void handoffEnvelopeIncludesRolesSelfHandoffAndEnforcesUtf8ByteLimit() throws Exception {
        long ownerId = 6508L;
        String ownerJwt = mintJwt(ownerId);

        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "solo-worker",
                                "displayName", "Solo Worker",
                                "role", "ANALYST"
                        ))))
                .andExpect(status().isCreated());

        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("step1");
        t1.setName("Step 1");
        t1.setTaskType("ECHO");
        t1.setAgentKey("solo-worker");

        CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
        t2.setTaskKey("step2");
        t2.setName("Step 2");
        t2.setTaskType("NOOP");
        t2.setDependsOn(List.of("step1"));
        t2.setAgentKey("solo-worker");

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Self Handoff UTF8 WF");
        req.setGoal("Verify structured envelope and 16384 UTF-8 byte limit");
        req.setTasks(List.of(t1, t2));

        Workflow wf = workflowService.createWorkflow(req, ownerId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, ownerId);

        // 4-byte UTF-8 emoji + escaped quotes + secret repeated to exceed 16,384 UTF-8 bytes
        String multiByteOutput = "{\"token\":\"super-secret-handoff-jwt\",\"summary\":\""
                + "\uD83D\uDE80\\\"a".repeat(3500) + "\"}";
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .taskKey("step1")
                .taskName("Step 1")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId("evt-utf8-self-handoff")
                .agentKey("solo-worker")
                .outputJson(multiByteOutput)
                .build());

        List<AgentMessage> messages = agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(exec.getId(), wf.getId(), ownerId);
        assertThat(messages).hasSize(1);
        AgentMessage msg = messages.get(0);
        assertThat(msg.getPayloadJson()).isNotNull();
        assertThat(msg.getPayloadJson()).doesNotContain("super-secret-handoff-jwt");
        assertThat(msg.getPayloadJson().getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(16_384);

        // Must be valid JSON with preserved envelope fields and bounded output preview
        var rootNode = objectMapper.readTree(msg.getPayloadJson());
        assertThat(rootNode.isObject()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = objectMapper.readValue(msg.getPayloadJson(), Map.class);
        assertThat(envelope.get("schemaVersion")).isEqualTo(1);
        assertThat(envelope.get("fromAgentKey")).isEqualTo("solo-worker");
        assertThat(envelope.get("fromRole")).isEqualTo("ANALYST");
        assertThat(envelope.get("toAgentKey")).isEqualTo("solo-worker");
        assertThat(envelope.get("toRole")).isEqualTo("ANALYST");
        assertThat(envelope.get("sourceTaskKey")).isEqualTo("step1");
        assertThat(envelope.get("sourceTaskType")).isEqualTo("ECHO");
        assertThat(envelope.get("targetTaskKey")).isEqualTo("step2");
        assertThat(envelope.get("targetTaskType")).isEqualTo("NOOP");
        assertThat(envelope.get("selfHandoff")).isEqualTo(true);
        assertThat(envelope.get("output")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> boundedOut = (Map<String, Object>) envelope.get("output");
        assertThat(boundedOut.get("truncated")).isEqualTo(true);
        assertThat(String.valueOf(boundedOut.get("preview"))).isNotBlank();

        outboxRepository.deleteAll(outboxRepository.findAll().stream()
                .filter(e -> String.valueOf(exec.getId()).equals(e.getPartitionKey()))
                .toList());
    }
}
