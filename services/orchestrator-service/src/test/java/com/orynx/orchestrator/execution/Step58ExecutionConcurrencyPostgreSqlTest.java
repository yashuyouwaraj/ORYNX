package com.orynx.orchestrator.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.TaskStartedEvent;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.schedule.DurableScheduleDispatcher;
import com.orynx.orchestrator.schedule.MissedFirePolicy;
import com.orynx.orchestrator.schedule.ScheduleConcurrencyPolicy;
import com.orynx.orchestrator.schedule.ScheduleDispatchStatus;
import com.orynx.orchestrator.schedule.ScheduleExecution;
import com.orynx.orchestrator.schedule.ScheduleExecutionRepository;
import com.orynx.orchestrator.schedule.ScheduleType;
import com.orynx.orchestrator.schedule.ScheduleVersionPolicy;
import com.orynx.orchestrator.schedule.WorkflowSchedule;
import com.orynx.orchestrator.schedule.WorkflowScheduleRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTaskDependencyRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterEach;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
        "orynx.scheduler.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step58ExecutionConcurrencyPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @org.junit.jupiter.api.BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @org.junit.jupiter.api.AfterAll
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
            .withDatabaseName("orynx_orch_step58")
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
    private WorkflowVersionRepository workflowVersionRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private WorkflowTaskDependencyRepository workflowTaskDependencyRepository;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowScheduleRepository scheduleRepository;

    @Autowired
    private ScheduleExecutionRepository scheduleExecutionRepository;

    @Autowired
    private DurableScheduleDispatcher scheduleDispatcher;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private com.orynx.orchestrator.kafka.KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        scheduleExecutionRepository.deleteAll();
        scheduleRepository.deleteAll();
        workflowExecutionTaskRepository.deleteAll();
        jdbcTemplate.update("UPDATE workflows SET current_version_id = NULL");
        outboxRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM execution_events");
        workflowExecutionRepository.deleteAll();
        workflowTaskDependencyRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowVersionRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String jwtFor(long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject("tenant-" + userId + "@orynx.test")
                .claim("userId", userId)
                .claim("role", "USER")
                .claim("tokenType", "USER")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Workflow createSampleWorkflow(long userId, String name) {
        UserContext.set(userId, "USER");
        try {
            CreateWorkflowRequest req = new CreateWorkflowRequest();
            req.setName(name);
            req.setGoal("Step 58 concurrency & input test");
            CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
            task.setTaskKey("echo-1");
            task.setName("echo-1");
            task.setTaskType("ECHO");
            task.setConfig(Map.of("message", "{{input.region}}"));
            req.setTasks(List.of(task));
            return workflowService.createWorkflow(req);
        } finally {
            UserContext.clear();
        }
    }

    @Test
    void concurrentExecutionsHaveIsolatedTasksInputsEventsAndMaxConcurrentLimit() throws Exception {
        Workflow wf = createSampleWorkflow(501L, "conc-input-wf");
        wf.setMaxConcurrentExecutions(2);
        workflowRepository.saveAndFlush(wf);

        String jwt501 = jwtFor(501L);
        String jwt999 = jwtFor(999L);

        // Start Execution 1 with APAC input
        MvcResult r1 = mockMvc.perform(post("/api/v1/workflows/" + wf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt501)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("input", Map.of("region", "APAC", "customerId", 101)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andReturn();
        long exec1Id = objectMapper.readTree(r1.getResponse().getContentAsString()).get("id").asLong();

        // Start Execution 2 concurrently while Execution 1 is STILL RUNNING
        MvcResult r2 = mockMvc.perform(post("/api/v1/workflows/" + wf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt501)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("input", Map.of("region", "EMEA", "customerId", 202)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andReturn();
        long exec2Id = objectMapper.readTree(r2.getResponse().getContentAsString()).get("id").asLong();
        assertThat(exec2Id).isNotEqualTo(exec1Id);

        // 3rd concurrent execution hits maxConcurrentExecutions=2
        mockMvc.perform(post("/api/v1/workflows/" + wf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt501)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        // Execution 1 completes while Execution 2 stays RUNNING
        executionEventConsumer.consumeTaskStarted(TaskStartedEvent.builder()
                .workflowId(wf.getId()).executionId(exec1Id).workflowName(wf.getName())
                .taskKey("echo-1").taskName("echo-1").taskType("ECHO").executionOrder(1).generation(1L).eventId("e1-start").build());
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId()).executionId(exec1Id).workflowName(wf.getName())
                .taskKey("echo-1").taskName("echo-1").taskType("ECHO").executionOrder(1)
                .success(true).attempts(1).generation(1L).eventId("e1-done").outputJson("{\"region\":\"APAC\"}").build());
        executionEventConsumer.consumeWorkflowCompleted(WorkflowCompletedEvent.builder()
                .workflowId(wf.getId()).executionId(exec1Id).workflowName(wf.getName())
                .success(true).generation(1L).eventId("e1-wf-done").build());

        Workflow afterExec1 = workflowRepository.findById(wf.getId()).orElseThrow();
        assertThat(afterExec1.getStatus()).isEqualTo(WorkflowStatus.RUNNING); // exec2 still RUNNING

        // Execution 2 task state remains PENDING and isolated from exec1
        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + exec1Id + "/tasks")
                        .header("Authorization", "Bearer " + jwt501))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("COMPLETED"));

        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + exec2Id + "/tasks")
                        .header("Authorization", "Bearer " + jwt501))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));

        // Cross-user ownership isolation
        mockMvc.perform(get("/api/v1/workflows/" + wf.getId() + "/executions/" + exec1Id + "/tasks")
                        .header("Authorization", "Bearer " + jwt999))
                .andExpect(status().isNotFound());

        // Execution 2 completes -> workflow summary transitions to COMPLETED
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId()).executionId(exec2Id).workflowName(wf.getName())
                .taskKey("echo-1").taskName("echo-1").taskType("ECHO").executionOrder(1)
                .success(true).attempts(1).generation(2L).eventId("e2-done").outputJson("{\"region\":\"EMEA\"}").build());
        executionEventConsumer.consumeWorkflowCompleted(WorkflowCompletedEvent.builder()
                .workflowId(wf.getId()).executionId(exec2Id).workflowName(wf.getName())
                .success(true).generation(2L).eventId("e2-wf-done").build());

        assertThat(workflowRepository.findById(wf.getId()).orElseThrow().getStatus()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(exec1Id, "echo-1").orElseThrow().getStatus())
                .isEqualTo(TaskStatus.COMPLETED);
    }

    @Test
    void inputValidationRejectsSecretSyntaxAndOversizedPayloadsAndSupportsStep57AllowConcurrency() throws Exception {
        Workflow wf = createSampleWorkflow(502L, "allow-sched-wf");
        String jwt502 = jwtFor(502L);

        // Secret syntax injection in input is rejected with 400
        mockMvc.perform(post("/api/v1/workflows/" + wf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt502)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("input", Map.of("bad", "{{secret:MY_KEY}}")))))
                .andExpect(status().isBadRequest());

        assertThatThrownBy(() -> ExecutionInputValidator.validateAndSerialize(Map.of("big", "x".repeat(33_000))))
                .isInstanceOf(IllegalArgumentException.class);

        // Step 57 ScheduleConcurrencyPolicy.ALLOW now dispatches overlapping runs cleanly!
        long baseMs = 1_767_225_600_000L;
        scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(502L)
                .name("Allow Overlap Schedule")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(baseMs)
                .versionPolicy(ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME)
                .missedFirePolicy(MissedFirePolicy.CATCH_UP_ALL)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.ALLOW)
                .scheduleGeneration(1L)
                .build());

        scheduleDispatcher.pollAndDispatchDueSchedules(baseMs + 120_000L, "node-allow");
        List<ScheduleExecution> dispatches = scheduleExecutionRepository.findAll();
        assertThat(dispatches).hasSizeGreaterThanOrEqualTo(2);
        assertThat(dispatches).allMatch(d -> d.getDispatchStatus() == ScheduleDispatchStatus.DISPATCHED);
    }

    @Test
    void auditRemediation_executionScopedControlDeterministicSummaryAndForbidOverlap() throws Exception {
        // 1. DagValidator allows {{input.*}} inside HTTP_CALL url
        Workflow httpWf;
        UserContext.set(503L, "USER");
        try {
            CreateWorkflowRequest req = new CreateWorkflowRequest();
            req.setName("http-input-wf");
            req.setGoal("HTTP_CALL input URL test");
            CreateWorkflowTaskRequest t = new CreateWorkflowTaskRequest();
            t.setTaskKey("call-api");
            t.setName("call-api");
            t.setTaskType("HTTP_CALL");
            t.setExecutionOrder(1);
            t.setDependsOn(List.of());
            t.setConfig(Map.of("method", "GET", "url", "https://api.example.com/{{input.region}}/items"));
            req.setTasks(List.of(t));
            httpWf = workflowService.createWorkflow(req);
        } finally {
            UserContext.clear();
        }
        assertThat(httpWf.getId()).isNotNull();

        String jwt503 = jwtFor(503L);
        String e1Body = mockMvc.perform(post("/api/v1/workflows/" + httpWf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt503)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long exec1 = objectMapper.readTree(e1Body).get("id").asLong();

        // 2. Atomic forbidOverlap rejects concurrent execution when one is active
        assertThatThrownBy(() -> workflowService.startExecution(
                httpWf.getId(), new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(), 503L, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("concurrent execution forbidden");

        // Start a second concurrent execution normally
        String e2Body = mockMvc.perform(post("/api/v1/workflows/" + httpWf.getId() + "/executions")
                        .header("Authorization", "Bearer " + jwt503)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        com.fasterxml.jackson.databind.JsonNode e2Json = objectMapper.readTree(e2Body);
        long exec2 = e2Json.get("id").asLong();
        long exec2Gen = e2Json.get("executionGeneration").asLong();

        // 3. Execution-scoped pause & cancel isolate exec1 while keeping workflow RUNNING for exec2
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/workflows/" + httpWf.getId() + "/executions/" + exec1 + "/pause")
                        .header("Authorization", "Bearer " + jwt503))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        assertThat(workflowRepository.findById(httpWf.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.RUNNING);

        // 4. Deterministic summary: exec2 (newer) fails, then exec1 resumes and completes -> summary preserves FAILED
        executionEventConsumer.consumeWorkflowCompleted(WorkflowCompletedEvent.builder()
                .workflowId(httpWf.getId()).executionId(exec2).workflowName(httpWf.getName())
                .success(false).generation(exec2Gen).eventId("e2-fail").build());

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/workflows/" + httpWf.getId() + "/executions/" + exec1 + "/resume")
                        .header("Authorization", "Bearer " + jwt503))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"));

        executionEventConsumer.consumeWorkflowCompleted(WorkflowCompletedEvent.builder()
                .workflowId(httpWf.getId()).executionId(exec1).workflowName(httpWf.getName())
                .success(true).generation(2L).eventId("e1-complete-late").build());

        assertThat(workflowRepository.findById(httpWf.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.FAILED);
    }
}
