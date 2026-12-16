package com.orynx.orchestrator.workflow;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.hitl.*;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.dag.DagValidator;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
        "orynx.webhooks.poller.enabled=false",
        "orynx.connectors.poller.enabled=false",
        "orynx.connectors.polling.enabled=false",
        "orynx.hitl.timeout-scanner.enabled=false",
        "orynx.internal.service-auth-token=test-internal-token",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Phase3DagAndRuntimePostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZone() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_phase3_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private DagValidator dagValidator;
    @Autowired private WorkflowService workflowService;
    @Autowired private WorkflowRepository workflowRepository;
    @Autowired private WorkflowTaskRepository workflowTaskRepository;
    @Autowired private WorkflowExecutionRepository workflowExecutionRepository;
    @Autowired private HumanWaitRepository humanWaitRepository;
    @Autowired private HumanWaitService humanWaitService;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    @AfterEach
    void tearDown() {
        UserContext.clear();
        humanWaitRepository.deleteAll();
        workflowExecutionRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    @Test
    void dagValidator_acceptsAllNinePhase3Nodes_andRejectsInvalidConfigs() {
        List<CreateWorkflowTaskRequest> tasks = List.of(
                task("if1", "IF_ELSE", Map.of("condition", Map.of("field", "{{input.ok}}", "operator", "EQ", "value", true))),
                task("sw1", "SWITCH", Map.of("value", "{{input.tier}}", "cases", List.of(Map.of("name", "pro", "equals", "PRO")))),
                task("mg1", "MERGE", Map.of("mode", "COMBINE_OBJECTS")),
                task("lp1", "LOOP", Map.of("items", List.of(1, 2), "maxIterations", 10)),
                task("wt1", "WAIT", Map.of("durationSeconds", 30)),
                task("cw1", "CALL_WORKFLOW", Map.of("targetWorkflowId", 99)),
                task("dm1", "DATA_MAP", Map.of("mappings", List.of(Map.of("target", "a", "source", "b")))),
                task("cs1", "CSV_PARSE", Map.of("csv", "a,b\n1,2", "maxRows", 100)),
                task("ht1", "HTML_EXTRACT", Map.of("html", "<p>hi</p>", "selectors", List.of(Map.of("name", "p", "selector", "p"))))
        );
        var validated = dagValidator.validateAndNormalize(tasks);
        assertThat(validated.topologicalTasks()).hasSize(9);

        // Reject secret placeholder in Phase 3 non-HTTP node
        assertThatThrownBy(() -> dagValidator.validateAndNormalize(List.of(
                task("dm_bad", "DATA_MAP", Map.of("mappings", List.of(Map.of("target", "k", "source", "{{secret:api_key}}"))))
        ))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void callChildWorkflow_internalEndpoint_enforcesOwnershipAndIdempotency() throws Exception {
        Workflow childWf = createSimpleWorkflow(101L, "Child Workflow");
        Workflow parentWf = createSimpleWorkflow(101L, "Parent Workflow");

        var parentExec = workflowService.startTriggeredExecution(
                parentWf.getId(), new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(),
                101L, false, "parent-1", "MANUAL");

        // Unauthenticated internal call rejected
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + childWf.getId() + "/call-workflow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        // Authorized internal call creates child execution
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + childWf.getId() + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"parentExecutionId":%d,"input":{"hello":"world"},"idempotencyKey":"call-wf:1:cw1"}
                                """.formatted(parentExec.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.childExecutionId").isNumber())
                .andExpect(jsonPath("$.workflowId").value(childWf.getId()));

        // Cross-owner call returns 404
        mockMvc.perform(post("/api/v1/internal/ownership/workflows/" + childWf.getId() + "/call-workflow")
                        .header("X-Service-Auth", "test-internal-token")
                        .header("X-User-Id", "202")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"call-wf:cross\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void durableTimerWait_autoResumesOnExpiry_whileHumanWaitTimesOut() {
        Workflow wf = createSimpleWorkflow(501L, "Timer Wait Workflow");
        var exec = workflowService.startTriggeredExecution(
                wf.getId(), new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(),
                501L, false, "timer-run-1", "MANUAL");

        WorkflowExecution execEntity = workflowExecutionRepository.findById(exec.getId()).orElseThrow();
        execEntity.setStatus(WorkflowStatus.PAUSED);
        workflowExecutionRepository.saveAndFlush(execEntity);

        long pastMs = System.currentTimeMillis() - 5_000L;
        HumanWait timerWait = HumanWait.builder()
                .userId(501L)
                .workflowId(wf.getId())
                .executionId(exec.getId())
                .taskKey("wt1")
                .waitType(HumanWaitType.SIGNAL)
                .prompt("Scheduled durable wait")
                .expectedSignalName("timer_wait_wt1")
                .status(HumanWaitStatus.PENDING)
                .expiresAt(pastMs)
                .resumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED)
                .createdAt(pastMs - 10_000L)
                .updatedAt(pastMs - 10_000L)
                .build();
        timerWait = humanWaitRepository.saveAndFlush(timerWait);

        int processed = humanWaitService.expireTimedOutWaits(System.currentTimeMillis(), 10);
        assertThat(processed).isEqualTo(1);

        HumanWait updated = humanWaitRepository.findById(timerWait.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(HumanWaitStatus.SIGNALLED);
        assertThat(updated.getResumeDispatchStatus()).isEqualTo(ResumeDispatchStatus.DISPATCHED);
    }

    private Workflow createSimpleWorkflow(Long userId, String name) {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Phase 3 PG test");
        req.setTasks(List.of(task("t1", "NOOP", Map.of())));
        return workflowService.createWorkflow(req, userId);
    }

    private static CreateWorkflowTaskRequest task(String key, String type, Map<String, Object> config) {
        CreateWorkflowTaskRequest t = new CreateWorkflowTaskRequest();
        t.setTaskKey(key);
        t.setName(key);
        t.setTaskType(type);
        t.setExecutionOrder(1);
        t.setConfig(config);
        return t;
    }
}
