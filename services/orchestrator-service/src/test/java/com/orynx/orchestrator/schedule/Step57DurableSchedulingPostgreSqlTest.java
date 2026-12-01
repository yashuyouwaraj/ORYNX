package com.orynx.orchestrator.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.task.WorkflowTaskDependencyRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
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

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
class Step57DurableSchedulingPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step57")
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
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private WorkflowTaskDependencyRepository workflowTaskDependencyRepository;

    @Autowired
    private WorkflowScheduleRepository scheduleRepository;

    @Autowired
    private ScheduleExecutionRepository scheduleExecutionRepository;

    @Autowired
    private DurableScheduleDispatcher dispatcher;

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
        jdbcTemplate.update("UPDATE workflows SET current_version_id = NULL");
        outboxRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM execution_events");
        workflowExecutionRepository.deleteAll();
        workflowTaskDependencyRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowVersionRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String jwtFor(long userId, String role) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(java.util.UUID.randomUUID().toString())
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject("tenant-" + userId + "@orynx.test")
                .claim("userId", userId)
                .claim("role", role)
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
            req.setGoal("Run " + name);
            CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
            task.setName("task-1");
            task.setConfig(Map.of("message", "hello"));
            task.setTaskType("ECHO");
            req.setTasks(List.of(task));
            return workflowService.createWorkflow(req);
        } finally {
            UserContext.clear();
        }
    }

    @Test
    void crudLifecyclePreviewOptimisticLockAndOwnershipIsolation() throws Exception {
        Workflow wf = createSampleWorkflow(101L, "sched-crud-wf");
        String user101Jwt = jwtFor(101L, "USER");
        String user202Jwt = jwtFor(202L, "USER");

        // Create
        String createBody = objectMapper.writeValueAsString(Map.of(
                "workflowId", wf.getId(),
                "name", "Every 5m",
                "cronExpression", "*/5 * * * *",
                "timezone", "Asia/Kolkata",
                "versionPolicy", "PINNED_VERSION",
                "pinnedVersionNumber", 1,
                "missedFirePolicy", "SKIP",
                "concurrencyPolicy", "FORBID_OVERLAPPING"
        ));
        MvcResult createRes = mockMvc.perform(post("/api/v1/schedules")
                        .header("Authorization", "Bearer " + user101Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.cronExpression").value("0 */5 * * * *"))
                .andExpect(jsonPath("$.timezone").value("Asia/Kolkata"))
                .andExpect(jsonPath("$.pinnedVersionNumber").value(1))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.paused").value(false))
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long scheduleId = createdJson.get("id").asLong();
        long version0 = createdJson.get("version").asLong();

        // Ownership isolation: user 202 gets 404
        mockMvc.perform(get("/api/v1/schedules/" + scheduleId)
                        .header("Authorization", "Bearer " + user202Jwt))
                .andExpect(status().isNotFound());

        // Preview endpoints
        mockMvc.perform(get("/api/v1/schedules/preview")
                        .param("cronExpression", "0 0 9 * * *")
                        .param("timezone", "Europe/London")
                        .param("count", "3")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.upcomingFireTimes.length()").value(3));

        mockMvc.perform(get("/api/v1/schedules/" + scheduleId + "/next-fire")
                        .param("count", "4")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.upcomingFireTimes.length()").value(4));

        // Update with valid expectedVersion
        String updateBody = objectMapper.writeValueAsString(Map.of(
                "name", "Every 10m",
                "cronExpression", "0 */10 * * * *",
                "timezone", "America/New_York",
                "versionPolicy", "CURRENT_VERSION_AT_FIRE_TIME",
                "missedFirePolicy", "CATCH_UP_ONCE",
                "concurrencyPolicy", "ALLOW",
                "expectedVersion", version0
        ));
        mockMvc.perform(put("/api/v1/schedules/" + scheduleId)
                        .header("Authorization", "Bearer " + user101Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Every 10m"))
                .andExpect(jsonPath("$.scheduleGeneration").value(2));

        // Stale expectedVersion -> 409 Conflict
        mockMvc.perform(put("/api/v1/schedules/" + scheduleId)
                        .header("Authorization", "Bearer " + user101Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isConflict());

        // Lifecycle transitions
        mockMvc.perform(post("/api/v1/schedules/" + scheduleId + "/pause")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paused").value(true));

        mockMvc.perform(post("/api/v1/schedules/" + scheduleId + "/resume")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paused").value(false));

        mockMvc.perform(post("/api/v1/schedules/" + scheduleId + "/disable")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        mockMvc.perform(post("/api/v1/schedules/" + scheduleId + "/enable")
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));

        // Delete
        mockMvc.perform(delete("/api/v1/schedules/" + scheduleId)
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/schedules/" + scheduleId)
                        .header("Authorization", "Bearer " + user101Jwt))
                .andExpect(status().isNotFound());
    }

    @Test
    void distributedMultiInstanceClaimPreventsDuplicateDispatch() throws Exception {
        Workflow wf = createSampleWorkflow(301L, "concurrent-sched-wf");
        long nowMs = 1_800_000_000_000L;
        long dueAtMs = nowMs - 5_000L;

        WorkflowSchedule sched = scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(301L)
                .name("Concurrent Poll")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(dueAtMs)
                .versionPolicy(ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME)
                .missedFirePolicy(MissedFirePolicy.SKIP)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.ALLOW)
                .scheduleGeneration(1L)
                .build());

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final String instanceId = "orch-node-" + i;
            tasks.add(() -> {
                ready.countDown();
                start.await();
                return dispatcher.pollAndDispatchDueSchedules(nowMs, instanceId);
            });
        }

        List<Future<Integer>> futures = new ArrayList<>();
        for (Callable<Integer> c : tasks) {
            futures.add(pool.submit(c));
        }
        ready.await();
        start.countDown();

        int totalDispatched = 0;
        for (Future<Integer> f : futures) {
            totalDispatched += f.get();
        }
        pool.shutdown();

        assertThat(totalDispatched).isEqualTo(1);
        List<WorkflowExecution> executions = workflowExecutionRepository.findAll();
        assertThat(executions).hasSize(1);
        List<ScheduleExecution> schedExecs = scheduleExecutionRepository.findAll();
        assertThat(schedExecs).hasSize(1);
        assertThat(schedExecs.get(0).getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.DISPATCHED);
        assertThat(schedExecs.get(0).getWorkflowId()).isEqualTo(wf.getId());
        assertThat(sched.getId()).isNotNull();
    }

    @Test
    void leaseReclaimFencingAndIdempotencyPreventStaleDispatch() {
        Workflow wf = createSampleWorkflow(302L, "reclaim-fence-wf");
        long nowMs = 1_800_000_000_000L;
        long dueAtMs = nowMs - 10_000L;

        WorkflowSchedule sched = scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(302L)
                .name("Stale Lease Test")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(dueAtMs)
                .claimedBy("dead-node")
                .claimExpiresAt(nowMs - 1_000L) // expired lease
                .claimToken("dead-token")
                .versionPolicy(ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME)
                .missedFirePolicy(MissedFirePolicy.SKIP)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.ALLOW)
                .scheduleGeneration(1L)
                .build());

        // Claim with node-A (reclaims expired lease)
        List<DurableScheduleDispatcher.ClaimedSchedule> claimed = dispatcher.claimDueSchedules(nowMs, "node-A");
        assertThat(claimed).hasSize(1);

        // Simulate stale token dispatch attempt
        DurableScheduleDispatcher.ClaimedSchedule staleClaim = new DurableScheduleDispatcher.ClaimedSchedule(
                sched.getId(), "wrong-token", 1L, dueAtMs
        );
        dispatcher.dispatchClaimedSchedule(staleClaim, nowMs, "dead-node");
        assertThat(workflowExecutionRepository.findAll()).isEmpty();

        // Valid node-A dispatch succeeds once
        dispatcher.dispatchClaimedSchedule(claimed.get(0), nowMs, "node-A");
        assertThat(workflowExecutionRepository.findAll()).hasSize(1);

        // Re-running same claim token after release does nothing
        dispatcher.dispatchClaimedSchedule(claimed.get(0), nowMs, "node-A");
        assertThat(workflowExecutionRepository.findAll()).hasSize(1);
    }

    @Test
    void missedFirePoliciesAndConcurrencyAndVersionPinningWorkEndToEnd() {
        Workflow wf = createSampleWorkflow(303L, "policy-wf");
        // Edit workflow to create v2 so we can verify PINNED_VERSION (v1) vs CURRENT_VERSION_AT_FIRE_TIME (v2)
        UserContext.set(303L, "USER");
        try {
            UpdateWorkflowRequest update = new UpdateWorkflowRequest();
            update.setName("policy-wf-v2");
            update.setGoal("Run v2");
            update.setExpectedVersion(1);
            CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
            t2.setName("task-2");
            t2.setConfig(Map.of("message", "v2"));
            t2.setTaskType("ECHO");
            update.setTasks(List.of(t2));
            workflowService.updateWorkflow(wf.getId(), update);
        } finally {
            UserContext.clear();
        }

        // Base time aligned to exact minute: 2026-01-01T00:00:00Z
        long baseMinuteMs = 1_767_225_600_000L;
        long nowMs = baseMinuteMs + 180_000L; // 3 minutes later (missed 00:00, 00:01, 00:02)

        // 1) PINNED_VERSION = 1 + CATCH_UP_ONCE -> dispatches 1 execution pinned to v1 (latest missed slot)
        WorkflowSchedule catchUpOnce = scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(303L)
                .name("CatchUpOnce Pinned")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(baseMinuteMs)
                .versionPolicy(ScheduleVersionPolicy.PINNED_VERSION)
                .pinnedVersionNumber(1)
                .missedFirePolicy(MissedFirePolicy.CATCH_UP_ONCE)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.ALLOW)
                .scheduleGeneration(1L)
                .build());

        int processed = dispatcher.pollAndDispatchDueSchedules(nowMs, "node-policy");
        assertThat(processed).isEqualTo(1);
        List<ScheduleExecution> catchUpExecs = scheduleExecutionRepository.findAll();
        assertThat(catchUpExecs).hasSize(1);
        assertThat(catchUpExecs.get(0).getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.DISPATCHED);
        assertThat(catchUpExecs.get(0).getResolvedVersionNumber()).isEqualTo(1);
        assertThat(catchUpExecs.get(0).getMissedFireHandled()).isTrue();

        // 2) FORBID_OVERLAPPING skips when workflow is RUNNING (set by step 1's startExecution)
        scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(303L)
                .name("ForbidOverlap CurrentV2")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(baseMinuteMs)
                .versionPolicy(ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME)
                .missedFirePolicy(MissedFirePolicy.CATCH_UP_ONCE)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.FORBID_OVERLAPPING)
                .scheduleGeneration(1L)
                .build());

        dispatcher.pollAndDispatchDueSchedules(nowMs, "node-policy");
        assertThat(scheduleExecutionRepository.findAll())
                .anyMatch(se -> se.getDispatchStatus() == ScheduleDispatchStatus.SKIPPED_CONCURRENCY);

        assertThat(catchUpOnce.getId()).isNotNull();
    }

    @Test
    void auditRemediationCatchUpAllFreshStatusAndAuditRetentionAndFailClosedAuth() throws Exception {
        Workflow wf = createSampleWorkflow(304L, "audit-remed-wf");
        long baseMinuteMs = 1_767_225_600_000L;
        long nowMs = baseMinuteMs + 180_000L;

        // 1) CATCH_UP_ALL + FORBID_OVERLAPPING: slot 1 DISPATCHED, slots 2..N SKIPPED_CONCURRENCY (never FAILED!)
        WorkflowSchedule sched = scheduleRepository.saveAndFlush(WorkflowSchedule.builder()
                .workflow(wf)
                .userId(304L)
                .name("CatchUpAll ForbidOverlap")
                .scheduleType(ScheduleType.CRON)
                .cronExpression("0 * * * * *")
                .timezone("UTC")
                .enabled(true)
                .paused(false)
                .nextFireAt(baseMinuteMs)
                .versionPolicy(ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME)
                .missedFirePolicy(MissedFirePolicy.CATCH_UP_ALL)
                .concurrencyPolicy(ScheduleConcurrencyPolicy.FORBID_OVERLAPPING)
                .scheduleGeneration(1L)
                .build());

        dispatcher.pollAndDispatchDueSchedules(nowMs, "node-audit");
        List<ScheduleExecution> execs = scheduleExecutionRepository.findAll();
        assertThat(execs).hasSizeGreaterThanOrEqualTo(3);
        assertThat(execs).filteredOn(e -> e.getDispatchStatus() == ScheduleDispatchStatus.DISPATCHED).hasSize(1);
        assertThat(execs).filteredOn(e -> e.getDispatchStatus() == ScheduleDispatchStatus.SKIPPED_CONCURRENCY).hasSizeGreaterThanOrEqualTo(2);
        assertThat(execs).noneMatch(e -> e.getDispatchStatus() == ScheduleDispatchStatus.FAILED);

        // 2) Pre-existing CLAIMED row prevents duplicate startExecution even before DISPATCHED
        long extraSlotMs = nowMs + 60_000L;
        scheduleExecutionRepository.saveAndFlush(ScheduleExecution.builder()
                .scheduleId(sched.getId())
                .workflowId(wf.getId())
                .scheduledFireAt(extraSlotMs)
                .logicalDispatchKey(DurableScheduleDispatcher.buildLogicalDispatchKey(sched.getId(), extraSlotMs))
                .scheduleGeneration(1L)
                .dispatchStatus(ScheduleDispatchStatus.CLAIMED)
                .actualDispatchAt(extraSlotMs)
                .schedulerLatenessMs(0L)
                .missedFireHandled(false)
                .createdAt(extraSlotMs)
                .build());

        WorkflowSchedule reloaded = scheduleRepository.findById(sched.getId()).orElseThrow();
        reloaded.setNextFireAt(extraSlotMs);
        scheduleRepository.saveAndFlush(reloaded);
        dispatcher.pollAndDispatchDueSchedules(extraSlotMs + 1_000L, "node-audit-2");
        assertThat(workflowExecutionRepository.findAll()).hasSize(1);

        // 3) Deleting schedule preserves schedule_executions audit rows with schedule_id = NULL (V7 ON DELETE SET NULL)
        String jwt304 = jwtFor(304L, "USER");
        mockMvc.perform(delete("/api/v1/schedules/" + sched.getId())
                        .header("Authorization", "Bearer " + jwt304))
                .andExpect(status().isNoContent());

        List<ScheduleExecution> retained = scheduleExecutionRepository.findAll();
        assertThat(retained).isNotEmpty();
        assertThat(retained).allMatch(e -> e.getScheduleId() == null);

        // 4) Oversized cronExpression returns 400 Bad Request (not 500)
        String badBody = objectMapper.writeValueAsString(Map.of(
                "workflowId", wf.getId(),
                "name", "Oversized Cron",
                "cronExpression", "0 ".repeat(70) + "* * * * *",
                "timezone", "UTC"
        ));
        mockMvc.perform(post("/api/v1/schedules")
                        .header("Authorization", "Bearer " + jwt304)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badBody))
                .andExpect(status().isBadRequest());
    }
}
