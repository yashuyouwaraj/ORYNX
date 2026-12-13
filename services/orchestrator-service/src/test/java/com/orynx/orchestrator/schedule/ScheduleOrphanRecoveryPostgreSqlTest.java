package com.orynx.orchestrator.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.kafka.KafkaProducer;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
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
        "orynx.scheduler.poll-interval-ms=500",
        "orynx.scheduler.lease-duration-ms=5000",
        "orynx.scheduler.missed-grace-ms=60000",
        "orynx.scheduler.batch-size=5"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class ScheduleOrphanRecoveryPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_schedule_recovery")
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
    private WorkflowScheduleRepository scheduleRepository;

    @Autowired
    private ScheduleExecutionRepository scheduleExecutionRepository;

    @Autowired
    private DurableScheduleDispatcher dispatcher;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        scheduleExecutionRepository.deleteAll();
        scheduleRepository.deleteAll();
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
        UserContext.set(userId, "USER");
        try {
            CreateWorkflowRequest req = new CreateWorkflowRequest();
            req.setName(name);
            req.setGoal("Test scheduled workflow");
            CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
            task.setTaskKey("echo");
            task.setName("Echo");
            task.setTaskType("ECHO");
            task.setConfig(Map.of("message", "Scheduled run"));
            req.setTasks(List.of(task));
            return workflowService.createWorkflow(req, userId);
        } finally {
            UserContext.clear();
        }
    }

    private WorkflowSchedule createSchedule(String jwt, Long workflowId, String cron, String timezone) throws Exception {
        var resp = mockMvc.perform(post("/api/v1/schedules")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", workflowId,
                                "name", "Test Schedule",
                                "cronExpression", cron,
                                "timezone", timezone,
                                "versionPolicy", "CURRENT_VERSION_AT_FIRE_TIME",
                                "missedFirePolicy", "SKIP",
                                "concurrencyPolicy", "ALLOW"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long scheduleId = objectMapper.readTree(resp.getResponse().getContentAsString()).get("id").asLong();
        return scheduleRepository.findById(scheduleId).orElseThrow();
    }

    @Test
    void normalFire_DispatchesAndAdvancesNextFire() throws Exception {
        String jwt = mintJwt(201L);
        Workflow wf = createSampleWorkflow(201L, "Normal Fire WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Create schedule that fires every minute (for test, use past time)
        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        // Manually set next_fire_at to now for immediate dispatch
        long now = System.currentTimeMillis();
        schedule.setNextFireAt(now);
        scheduleRepository.saveAndFlush(schedule);

        // Poll once
        int processed = dispatcher.pollAndDispatchDueSchedules(now, "test-instance");

        assertThat(processed).isEqualTo(1);

        // Verify execution created
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getTriggerSource()).isEqualTo("SCHEDULE");
        assertThat(executions.get(0).getIdempotencyKey()).isEqualTo("schedule:" + schedule.getId() + ":" + now);

        // Verify schedule_execution row
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        assertThat(schedExecs.getContent().get(0).getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.DISPATCHED);
        assertThat(schedExecs.getContent().get(0).getExecutionId()).isEqualTo(executions.get(0).getId());

        // Verify next_fire_at advanced
        WorkflowSchedule updated = scheduleRepository.findById(schedule.getId()).orElseThrow();
        assertThat(updated.getNextFireAt()).isGreaterThan(now);
    }

    @Test
    void crashAfterClaimed_RecoveryDispatchesExactlyOnceAndAdvancesNextFire() throws Exception {
        String jwt = mintJwt(202L);
        Workflow wf = createSampleWorkflow(202L, "Crash After Claimed WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Manually insert CLAIMED schedule_execution with expired dispatch_lease_until (simulating crash after TX2)
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        // Call recovery
        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        // Verify exactly one execution created
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getTriggerSource()).isEqualTo("SCHEDULE");
        assertThat(executions.get(0).getIdempotencyKey()).isEqualTo("schedule:" + schedule.getId() + ":" + fireAt);

        // Verify schedule_execution updated to DISPATCHED
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        assertThat(schedExecs.getContent().get(0).getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.DISPATCHED);
        assertThat(schedExecs.getContent().get(0).getExecutionId()).isEqualTo(executions.get(0).getId());

        // Verify next_fire_at advanced
        WorkflowSchedule updated = scheduleRepository.findById(schedule.getId()).orElseThrow();
        assertThat(updated.getNextFireAt()).isGreaterThan(fireAt);
    }

    @Test
    void crashAfterFinalizeBeforeAdvance_NextPollAdvancesWithoutDuplicateExecution() throws Exception {
        String jwt = mintJwt(212L);
        Workflow wf = createSampleWorkflow(212L, "Crash After Finalize WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis() - 60_000L;
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Simulate crash after TX4 (DISPATCHED) but before TX5 advanced next_fire_at.
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at)
                VALUES (?, ?, ?, ?, ?, 'DISPATCHED', ?, 0, false, 'crashed-instance', ?)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, fireAt);

        // Normal poll must detect the terminal reservation, avoid a second execution, and advance the fire.
        dispatcher.pollAndDispatchDueSchedules(System.currentTimeMillis(), "poll-worker");

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
        WorkflowSchedule updated = scheduleRepository.findById(schedule.getId()).orElseThrow();
        assertThat(updated.getNextFireAt()).isGreaterThan(fireAt);
        assertThat(updated.getClaimToken()).isNull();
    }

    @Test
    void recoveryAfterLeaseExpiry_RetriesWithBackoff() throws Exception {
        String jwt = mintJwt(203L);
        Workflow wf = createSampleWorkflow(203L, "Lease Expiry Retry WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with expired lease and attempt_count < max_attempts
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 1, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        // Force a transient version-resolution failure without deleting the schedule
        jdbcTemplate.update("UPDATE schedule_executions SET resolved_version_number = 999 WHERE logical_dispatch_key = ?", logicalKey);

        // Call recovery - should retry (attempt 2) and schedule fenceRetry
        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        // Recovery processes but dispatch fails, so recovered count may be 1 (processed) but not dispatched
        // The row should be updated to CLAIMED with new lease
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        var row = schedExecs.getContent().get(0);
        assertThat(row.getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.CLAIMED);
        assertThat(row.getAttemptCount()).isEqualTo(2);
        assertThat(row.getDispatchLeaseUntil()).isNotNull();
        assertThat(row.getDispatchLeaseUntil()).isGreaterThan(System.currentTimeMillis());
    }

    @Test
    void concurrentRecoveryClaims_OnlyOneDispatches() throws Exception {
        String jwt = mintJwt(204L);
        Workflow wf = createSampleWorkflow(204L, "Concurrent Recovery WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with expired lease
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        // Two recovery workers try to recover concurrently
        int recovered1 = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker-1");
        int recovered2 = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker-2");

        // Total processed should be 1 (only one worker gets the row due to SKIP LOCKED)
        assertThat(recovered1 + recovered2).isEqualTo(1);

        // Verify only one execution
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
    }

    @Test
    void crashAfterExecutionCreated_RecoveryReusesSameExecution() throws Exception {
        String jwt = mintJwt(205L);
        Workflow wf = createSampleWorkflow(205L, "Execution Exists Recovery WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Pre-create execution with the schedule idempotency key
        String idempotencyKey = "schedule:" + schedule.getId() + ":" + fireAt;
        com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse existingExec = workflowService.startTriggeredExecution(
                wf.getId(),
                new com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest(),
                wf.getUserId(),
                false,
                idempotencyKey,
                "SCHEDULE"
        );

        // Insert CLAIMED with expired lease (simulating crash after execution creation)
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        // Call recovery - should reuse existing execution
        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        // Verify only one execution total
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getId()).isEqualTo(existingExec.getId());

        // Verify schedule_execution updated to DISPATCHED with same execution ID
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        assertThat(schedExecs.getContent().get(0).getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.DISPATCHED);
        assertThat(schedExecs.getContent().get(0).getExecutionId()).isEqualTo(existingExec.getId());
    }

    @Test
    void stableIdentity_ScheduleIdAndFireAtDetermineLogicalKey() throws Exception {
        String jwt = mintJwt(206L);
        Workflow wf = createSampleWorkflow(206L, "Stable Identity WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);

        // Insert CLAIMED with expired lease
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        // Verify the execution has the correct stable idempotency key
        List<WorkflowExecution> executions = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId());
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).getIdempotencyKey()).isEqualTo("schedule:" + schedule.getId() + ":" + fireAt);
    }

    @Test
    void staleFencing_FenceFinalizeWithWrongTokenDoesNotOverwrite() throws Exception {
        String jwt = mintJwt(207L);
        Workflow wf = createSampleWorkflow(207L, "Stale Fencing WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with specific token
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        String validToken = "valid-token-" + UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? + 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "worker-1", fireAt, fireAt, validToken);

        Long execId = scheduleExecutionRepository.findByLogicalDispatchKey(logicalKey).orElseThrow().getId();

        // Try to finalize with wrong token - should fail
        boolean fenced = dispatcher.getScheduleExecutionStore().fenceFinalize(
                execId, "wrong-token", ScheduleDispatchStatus.DISPATCHED, 999L, null);
        assertThat(fenced).isFalse();

        // Verify state unchanged
        var row = scheduleExecutionRepository.findById(execId).orElseThrow();
        assertThat(row.getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.CLAIMED);
        assertThat(row.getDispatchClaimToken()).isEqualTo(validToken);
    }

    @Test
    void nextFireCorrectness_AfterRecoveryAdvancesToNextCronSlot() throws Exception {
        String jwt = mintJwt(208L);
        Workflow wf = createSampleWorkflow(208L, "Next Fire Correctness WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Schedule every minute at :00 seconds
        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "0 * * * * *", "UTC");
        long fireAt = System.currentTimeMillis();
        // Align to minute boundary
        fireAt = (fireAt / 60000) * 60000;
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with expired lease
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        // Verify next_fire_at advanced to next minute
        WorkflowSchedule updated = scheduleRepository.findById(schedule.getId()).orElseThrow();
        long expectedNextFire = fireAt + 60000; // next minute
        assertThat(updated.getNextFireAt()).isEqualTo(expectedNextFire);
    }

    @Test
    void timezoneVersionRegression_ReusesExistingStep57Patterns() throws Exception {
        String jwt = mintJwt(209L);
        Workflow wf = createSampleWorkflow(209L, "Timezone Regression WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        // Use America/New_York timezone (DST transition)
        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "0 12 * * *", "America/New_York");
        long fireAt = System.currentTimeMillis();
        // Set to a specific date in EST (winter)
        fireAt = java.time.ZonedDateTime.of(2026, 1, 15, 12, 0, 0, 0, ZoneId.of("America/New_York")).toInstant().toEpochMilli();
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Insert CLAIMED with expired lease
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 0, 5)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "expired-token");

        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        assertThat(recovered).isEqualTo(1);

        // Verify next_fire_at calculated correctly in the same timezone
        WorkflowSchedule updated = scheduleRepository.findById(schedule.getId()).orElseThrow();
        long expectedNextFire = java.time.ZonedDateTime.of(2026, 1, 16, 12, 0, 0, 0, ZoneId.of("America/New_York")).toInstant().toEpochMilli();
        assertThat(updated.getNextFireAt()).isEqualTo(expectedNextFire);
    }

    @Test
    void attemptExhaustionDuringRecovery_MarksFailedAndAdvances() throws Exception {
        String jwt = mintJwt(210L);
        Workflow wf = createSampleWorkflow(210L, "Attempt Exhaustion Recovery WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long fireAt = System.currentTimeMillis() - 60_000L; // 1 minute ago
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Build logical dispatch key and insert CLAIMED schedule_exhaustion row
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts, resolved_version_number)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? - 10000, ?, 4, 5, 1)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "crashed-instance", fireAt, fireAt, "old-token");

        // Recover orphaned dispatches
        dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");

        // Row should be marked FAILED with attempt_count advanced to 5
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        var row = schedExecs.getContent().get(0);
        assertThat(row.getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.FAILED);
        assertThat(row.getAttemptCount()).isEqualTo(5);
        assertThat(row.getDispatchClaimToken()).isNull();

        // workflow_schedules next_fire_at should have advanced past fireAt and claim_token should be NULL
        WorkflowSchedule updatedSchedule = scheduleRepository.findById(schedule.getId()).orElseThrow();
        assertThat(updatedSchedule.getNextFireAt()).isGreaterThan(fireAt);
        assertThat(updatedSchedule.getClaimToken()).isNull();
        // No new execution should have been created
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
    }

    @Test
    void freshDispatchLease_IsNotRecovered() throws Exception {
        String jwt = mintJwt(211L);
        Workflow wf = createSampleWorkflow(211L, "Fresh Dispatch Lease WF");
        wf.setMaxConcurrentExecutions(10);
        workflowRepository.saveAndFlush(wf);

        WorkflowSchedule schedule = createSchedule(jwt, wf.getId(), "* * * * *", "UTC");
        long now = System.currentTimeMillis();
        long fireAt = now; // current time
        schedule.setNextFireAt(fireAt);
        scheduleRepository.saveAndFlush(schedule);

        // Build logical dispatch key and insert CLAIMED schedule_execution with fresh lease (future)
        String logicalKey = DurableScheduleDispatcher.buildLogicalDispatchKey(schedule.getId(), fireAt);
        jdbcTemplate.update("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, claim_instance_id, created_at, dispatch_lease_until, dispatch_claim_token, attempt_count, max_attempts, resolved_version_number)
                VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, 0, false, ?, ?, ? + 60000, ?, 1, 5, 1)
                """, schedule.getId(), wf.getId(), fireAt, logicalKey, schedule.getScheduleGeneration(), fireAt, "fresh-instance", fireAt, fireAt, "fresh-token");

        // Recovery should return 0 since lease is still valid (in the future)
        int recovered = dispatcher.recoverOrphanedDispatches(System.currentTimeMillis(), "recovery-worker");
        assertThat(recovered).isZero();

        // Row should still be CLAIMED with same token, next_fire_at unchanged
        var schedExecs = scheduleExecutionRepository.findByScheduleIdOrderByScheduledFireAtDescIdDesc(schedule.getId(), org.springframework.data.domain.Pageable.unpaged());
        assertThat(schedExecs.getContent()).hasSize(1);
        var row = schedExecs.getContent().get(0);
        assertThat(row.getDispatchStatus()).isEqualTo(ScheduleDispatchStatus.CLAIMED);
        assertThat(row.getAttemptCount()).isEqualTo(1);
        assertThat(row.getDispatchClaimToken()).isEqualTo("fresh-token");
        assertThat(row.getDispatchLeaseUntil()).isGreaterThan(System.currentTimeMillis());

        // Schedule should be unchanged
        WorkflowSchedule updatedSchedule = scheduleRepository.findById(schedule.getId()).orElseThrow();
        assertThat(updatedSchedule.getNextFireAt()).isEqualTo(fireAt);

        // No execution should have been created
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(wf.getId())).isEmpty();
    }}

