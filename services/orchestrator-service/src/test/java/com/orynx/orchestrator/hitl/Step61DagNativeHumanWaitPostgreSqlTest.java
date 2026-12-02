package com.orynx.orchestrator.hitl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dag.DagValidator;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.TaskStatus;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 61: PostgreSQL 17 Testcontainers integration verification for DAG-native HUMAN_WAIT
 * tasks, DagValidator rules, ExecutionEventConsumer pause->wait materialization (idempotent &
 * generation-fenced), response payload persistence into WorkflowExecutionTask.outputJson,
 * RESUME outbox completedTaskOutputs propagation, final-node completion, reject, and timeout.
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
class Step61DagNativeHumanWaitPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step61_test")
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
    private DagValidator dagValidator;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired
    private HumanWaitRepository humanWaitRepository;

    @Autowired
    private HumanWaitService humanWaitService;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("owner" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void dagValidatorEnforcesHumanWaitContract() {
        CreateWorkflowTaskRequest validApproval = new CreateWorkflowTaskRequest();
        validApproval.setTaskKey("approve_release");
        validApproval.setName("Approve Release");
        validApproval.setTaskType("HUMAN_WAIT");
        validApproval.setConfig(Map.of(
                "waitType", "APPROVAL",
                "prompt", "{{input.message}}",
                "timeoutSeconds", 300
        ));

        CreateWorkflowTaskRequest downstream = new CreateWorkflowTaskRequest();
        downstream.setTaskKey("deploy");
        downstream.setName("Deploy");
        downstream.setTaskType("ECHO");
        downstream.setDependsOn(List.of("approve_release"));
        downstream.setConfig(Map.of("ticket", "{{tasks.approve_release.output.ticket}}"));

        DagValidator.ValidatedDag validated = dagValidator.validateAndNormalize(List.of(validApproval, downstream));
        assertThat(validated.topologicalTasks()).hasSize(2);
        assertThat(validated.topologicalTasks().get(0).taskType()).isEqualTo("HUMAN_WAIT");

        // Reject missing expectedSignalName for SIGNAL
        CreateWorkflowTaskRequest badSignal = new CreateWorkflowTaskRequest();
        badSignal.setTaskKey("sig1");
        badSignal.setName("Bad Signal");
        badSignal.setTaskType("HUMAN_WAIT");
        badSignal.setConfig(Map.of("waitType", "SIGNAL", "prompt", "Wait for QA"));
        assertThatThrownBy(() -> dagValidator.validateAndNormalize(List.of(badSignal)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expectedSignalName");

        // Reject secret syntax in HUMAN_WAIT config
        CreateWorkflowTaskRequest secretLeak = new CreateWorkflowTaskRequest();
        secretLeak.setTaskKey("sec1");
        secretLeak.setName("Secret Leak");
        secretLeak.setTaskType("HUMAN_WAIT");
        secretLeak.setConfig(Map.of("waitType", "APPROVAL", "prompt", "{{secret:API_KEY}}"));
        assertThatThrownBy(() -> dagValidator.validateAndNormalize(List.of(secretLeak)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not reference secrets");

        // Reject unknown config key
        CreateWorkflowTaskRequest unknownKey = new CreateWorkflowTaskRequest();
        unknownKey.setTaskKey("unk1");
        unknownKey.setName("Unknown Key");
        unknownKey.setTaskType("HUMAN_WAIT");
        unknownKey.setConfig(Map.of("waitType", "APPROVAL", "prompt", "Ok", "rogueField", "x"));
        assertThatThrownBy(() -> dagValidator.validateAndNormalize(List.of(unknownKey)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported config key");
    }

    @Test
    void dagPauseCreatesIdempotentWaitAndApprovalPropagatesOutputInResumeOutbox() throws Exception {
        String userJwt = mintJwt(801L);

        CreateWorkflowTaskRequest prep = new CreateWorkflowTaskRequest();
        prep.setTaskKey("prep");
        prep.setName("Prep");
        prep.setTaskType("NOOP");

        CreateWorkflowTaskRequest waitTask = new CreateWorkflowTaskRequest();
        waitTask.setTaskKey("approve_deploy");
        waitTask.setName("Approve Deploy");
        waitTask.setTaskType("HUMAN_WAIT");
        waitTask.setDependsOn(List.of("prep"));
        waitTask.setConfig(Map.of(
                "waitType", "APPROVAL",
                "prompt", "Approve production deploy",
                "timeoutSeconds", 600
        ));

        CreateWorkflowTaskRequest deploy = new CreateWorkflowTaskRequest();
        deploy.setTaskKey("deploy");
        deploy.setName("Deploy");
        deploy.setTaskType("ECHO");
        deploy.setDependsOn(List.of("approve_deploy"));
        deploy.setConfig(Map.of("ticket", "{{tasks.approve_deploy.output.ticket}}"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step61 DAG HITL WF");
        req.setGoal("Verify DAG-native HITL");
        req.setTasks(List.of(prep, waitTask, deploy));

        Workflow wf = workflowService.createWorkflow(req, 801L);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, 801L);

        // Mark prep completed to reflect execution progress prior to wait node
        WorkflowExecutionTask prepRow = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(exec.getId(), "prep").orElseThrow();
        prepRow.setStatus(TaskStatus.COMPLETED);
        workflowExecutionTaskRepository.saveAndFlush(prepRow);

        WorkflowExecutionPausedEvent.HumanWaitSpec waitSpec = WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                .taskKey("approve_deploy")
                .waitType("APPROVAL")
                .prompt("Approve production deploy")
                .timeoutSeconds(600L)
                .build();

        // Stale generation (gen=0) must be ignored
        executionEventConsumer.consumeWorkflowExecutionPaused(WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .lastCompletedExecutionOrder(1)
                .generation(0L)
                .eventId("stale-pause-evt")
                .humanWaits(List.of(waitSpec))
                .build());
        assertThat(humanWaitRepository.findByExecutionIdAndStatus(exec.getId(), HumanWaitStatus.PENDING)).isEmpty();

        // Valid pause event (gen=1) pauses execution and materializes PENDING human wait
        WorkflowExecutionPausedEvent validPause = WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .lastCompletedExecutionOrder(1)
                .generation(1L)
                .eventId("valid-pause-evt-1")
                .humanWaits(List.of(waitSpec))
                .build();
        executionEventConsumer.consumeWorkflowExecutionPaused(validPause);

        // Duplicate delivery of the same pause event must be idempotent (still 1 wait)
        executionEventConsumer.consumeWorkflowExecutionPaused(validPause);

        List<HumanWait> pendingWaits = humanWaitRepository.findByExecutionIdAndStatus(exec.getId(), HumanWaitStatus.PENDING);
        assertThat(pendingWaits).hasSize(1);
        HumanWait wait = pendingWaits.get(0);
        assertThat(wait.getTaskKey()).isEqualTo("approve_deploy");
        assertThat(wait.getUserId()).isEqualTo(801L);
        assertThat(workflowExecutionRepository.findById(exec.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.PAUSED);

        // Approve wait via REST API with structured payload
        mockMvc.perform(post("/api/v1/human-waits/" + wait.getId() + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "executionId", exec.getId(),
                                "decision", "APPROVE",
                                "comment", "LGTM",
                                "payload", Map.of("ticket", "CHG-777", "region", "eu-west-1")
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));

        // Verify WorkflowExecutionTask for approve_deploy is COMPLETED with structured outputJson
        WorkflowExecutionTask waitExecTask = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(exec.getId(), "approve_deploy").orElseThrow();
        assertThat(waitExecTask.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        JsonNode taskOut = objectMapper.readTree(waitExecTask.getOutputJson());
        assertThat(taskOut.get("ticket").asText()).isEqualTo("CHG-777");
        assertThat(taskOut.get("region").asText()).isEqualTo("eu-west-1");
        assertThat(taskOut.get("status").asText()).isEqualTo("APPROVED");
        assertThat(taskOut.get("decision").asText()).isEqualTo("APPROVE");

        // Verify RESUME outbox event carries completedTaskKeys + completedTaskOutputs for execution-service
        List<OrchestratorOutboxEvent> outboxEvents = outboxRepository.findAll();
        JsonNode resumePayload = outboxEvents.stream()
                .filter(e -> "WorkflowExecutionRequestEvent".equals(e.getEventType()))
                .map(e -> {
                    try {
                        return objectMapper.readTree(e.getPayloadJson());
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                })
                .filter(node -> "RESUME".equals(node.path("executionMode").asText())
                        && exec.getId().equals(node.path("executionId").asLong()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected RESUME outbox event for execution " + exec.getId()));

        assertThat(resumePayload.path("completedTaskKeys").toString()).contains("approve_deploy");
        assertThat(resumePayload.path("completedTaskOutputs").path("approve_deploy").path("ticket").asText())
                .isEqualTo("CHG-777");
        assertThat(resumePayload.path("generation").asLong()).isEqualTo(2L);
    }

    @Test
    void finalNodeHumanWaitAndRejectTimeoutTaskTransitionsWorkCleanly() throws Exception {
        String userJwt = mintJwt(802L);

        CreateWorkflowTaskRequest finalWait = new CreateWorkflowTaskRequest();
        finalWait.setTaskKey("final_gate");
        finalWait.setName("Final Gate");
        finalWait.setTaskType("HUMAN_WAIT");
        finalWait.setConfig(Map.of(
                "waitType", "APPROVAL",
                "prompt", "Final approval",
                "timeoutSeconds", 10
        ));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step61 Final Gate WF");
        req.setGoal("Final node HITL");
        req.setTasks(List.of(finalWait));
        Workflow wf = workflowService.createWorkflow(req, 802L);

        // 1. Final-node approval dispatches RESUME without "No remaining tasks to resume" failure
        WorkflowExecutionResponse execApprove = workflowService.startExecution(wf.getId(), null, 802L);
        executionEventConsumer.consumeWorkflowExecutionPaused(WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(execApprove.getId())
                .workflowName(wf.getName())
                .generation(1L)
                .eventId("pause-final-1")
                .humanWaits(List.of(WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                        .taskKey("final_gate").waitType("APPROVAL").prompt("Final approval").build()))
                .build());
        HumanWait wait1 = humanWaitRepository.findByExecutionIdAndStatus(execApprove.getId(), HumanWaitStatus.PENDING).get(0);

        mockMvc.perform(post("/api/v1/human-waits/" + wait1.getId() + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));
        assertThat(workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(execApprove.getId(), "final_gate")
                .orElseThrow().getStatus()).isEqualTo(TaskStatus.COMPLETED);

        // 2. Reject cancels wait task + execution
        WorkflowExecutionResponse execReject = workflowService.startExecution(wf.getId(), null, 802L);
        long rejectGen = workflowExecutionRepository.findById(execReject.getId()).orElseThrow().getExecutionGeneration();
        executionEventConsumer.consumeWorkflowExecutionPaused(WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(execReject.getId())
                .workflowName(wf.getName())
                .generation(rejectGen)
                .eventId("pause-final-2")
                .humanWaits(List.of(WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                        .taskKey("final_gate").waitType("APPROVAL").prompt("Final approval").build()))
                .build());
        HumanWait wait2 = humanWaitRepository.findByExecutionIdAndStatus(execReject.getId(), HumanWaitStatus.PENDING).get(0);

        mockMvc.perform(post("/api/v1/human-waits/" + wait2.getId() + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "REJECT", "comment", "Blocked"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(execReject.getId(), "final_gate")
                .orElseThrow().getStatus()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(workflowExecutionRepository.findById(execReject.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.CANCELLED);

        // 3. Timeout cancels wait task + execution
        WorkflowExecutionResponse execTimeout = workflowService.startExecution(wf.getId(), null, 802L);
        long timeoutGen = workflowExecutionRepository.findById(execTimeout.getId()).orElseThrow().getExecutionGeneration();
        executionEventConsumer.consumeWorkflowExecutionPaused(WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(execTimeout.getId())
                .workflowName(wf.getName())
                .generation(timeoutGen)
                .eventId("pause-final-3")
                .humanWaits(List.of(WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                        .taskKey("final_gate").waitType("APPROVAL").prompt("Final approval").timeoutSeconds(10L).build()))
                .build());

        int expired = humanWaitService.expireTimedOutWaits(System.currentTimeMillis() + 60_000L, 10);
        assertThat(expired).isEqualTo(1);
        assertThat(workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(execTimeout.getId(), "final_gate")
                .orElseThrow().getStatus()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(workflowExecutionRepository.findById(execTimeout.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.CANCELLED);
    }

    @Test
    void redeliveredPauseAfterPartialParallelWaitApprovalDoesNotRecreateSettledWait() throws Exception {
        String userJwt = mintJwt(803L);

        CreateWorkflowTaskRequest gateA = new CreateWorkflowTaskRequest();
        gateA.setTaskKey("gate_a");
        gateA.setName("Gate A");
        gateA.setTaskType("HUMAN_WAIT");
        gateA.setConfig(Map.of("waitType", "APPROVAL", "prompt", "Approve A"));

        CreateWorkflowTaskRequest gateB = new CreateWorkflowTaskRequest();
        gateB.setTaskKey("gate_b");
        gateB.setName("Gate B");
        gateB.setTaskType("HUMAN_WAIT");
        gateB.setConfig(Map.of("waitType", "SIGNAL", "prompt", "Signal B", "expectedSignalName", "sig_b"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step61 Parallel Gates WF");
        req.setGoal("Parallel gates redelivery guard");
        req.setTasks(List.of(gateA, gateB));
        Workflow wf = workflowService.createWorkflow(req, 803L);

        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, 803L);
        long gen = workflowExecutionRepository.findById(exec.getId()).orElseThrow().getExecutionGeneration();

        WorkflowExecutionPausedEvent pauseEvent = WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .workflowName(wf.getName())
                .generation(gen)
                .eventId("pause-parallel-1")
                .humanWaits(List.of(
                        WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                                .taskKey("gate_a").waitType("APPROVAL").prompt("Approve A").build(),
                        WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                                .taskKey("gate_b").waitType("SIGNAL").prompt("Signal B").expectedSignalName("sig_b").build()
                ))
                .build();
        executionEventConsumer.consumeWorkflowExecutionPaused(pauseEvent);

        HumanWait waitA = humanWaitRepository.findByExecutionIdAndTaskKeyAndStatus(exec.getId(), "gate_a", HumanWaitStatus.PENDING)
                .orElseThrow();

        // Approve gate_a only; execution stays PAUSED at same generation because gate_b is still PENDING
        mockMvc.perform(post("/api/v1/human-waits/" + waitA.getId() + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // Redeliver the exact same pause event at the same generation: gate_a must NOT be recreated!
        executionEventConsumer.consumeWorkflowExecutionPaused(pauseEvent);

        assertThat(humanWaitRepository.findByExecutionIdAndTaskKeyAndStatus(exec.getId(), "gate_a", HumanWaitStatus.PENDING))
                .isEmpty();
        assertThat(humanWaitRepository.findByExecutionIdAndStatus(exec.getId(), HumanWaitStatus.PENDING))
                .hasSize(1)
                .extracting(HumanWait::getTaskKey)
                .containsExactly("gate_b");
    }
}
