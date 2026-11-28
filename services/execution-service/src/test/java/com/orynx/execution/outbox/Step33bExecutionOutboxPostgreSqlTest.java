package com.orynx.execution.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.ExecutionCoordinationStatus;
import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.coordination.WorkflowExecutionCoordinationRepository;
import com.orynx.execution.dag.DagExecutionCoordinator;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.TaskStartedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.kafka.ExecutionRequestConsumer;
import com.orynx.execution.recovery.ExecutionRecoveryScanner;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import com.orynx.execution.observability.ExecutionKafkaTracePropagator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_execution",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.jpa.hibernate.ddl-auto=validate",
        "orynx.execution.outbox.relay-enabled=false",
        "orynx.execution.outbox.cleanup.enabled=false",
        "spring.kafka.listener.auto-startup=false"
})
@Testcontainers(disabledWithoutDocker = true)
class Step33bExecutionOutboxPostgreSqlTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step33b_test")
            .withUsername("orynx")
            .withPassword("orynx");

    private static java.util.TimeZone previousTimeZone;

    @BeforeAll
    static void preMigrateOrchestratorSharedTables() {
        previousTimeZone = java.util.TimeZone.getDefault();
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Path orchMigrationDir = Path.of("..").toAbsolutePath().normalize()
                .resolve("orchestrator-service/src/main/resources/db/migration");
        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + orchMigrationDir)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            java.util.TimeZone.setDefault(previousTimeZone);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Autowired
    private ExecutionOutboxWriter outboxWriter;

    @Autowired
    private ExecutionOutboxStore outboxStore;

    @Autowired
    private ExecutionOutboxRepository outboxRepository;

    @Autowired
    private ExecutionOutboxReplayAuditRepository replayAuditRepository;

    @Autowired
    private ExecutionOutboxReplayService replayService;

    @Autowired
    private ExecutionOutboxCleanupScheduler cleanupScheduler;

    @Autowired
    private WorkflowExecutionCoordinationRepository coordinationRepository;

    @Autowired
    private TaskCheckpointService taskCheckpointService;

    @Autowired
    private WorkflowTaskCheckpointRepository checkpointRepository;

    @Autowired
    private ExecutionCoordinationService coordinationService;

    @Autowired
    private ExecutionRecoveryScanner recoveryScanner;

    @Autowired
    private DagExecutionCoordinator dagExecutionCoordinator;

    @Autowired
    private ExecutionRequestConsumer executionRequestConsumer;

    @Autowired
    private ExecutionOutboxProperties outboxProperties;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("DELETE FROM execution_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM execution_outbox_events");
        jdbcTemplate.execute("DELETE FROM workflow_task_checkpoints");
        jdbcTemplate.execute("DELETE FROM workflow_execution_coordination");
        reset(kafkaTemplate);
    }

    @Test
    void writer_requiresActiveTransactionAndRollsBackAtomically() {
        ExecutionOutboxSpec spec = ExecutionOutboxSpec.forTaskStarted(
                TaskStartedEvent.builder().workflowId(500L).taskKey("t1").eventId("ev-no-tx").build()
        );
        assertThatThrownBy(() -> outboxWriter.enqueue(spec))
                .isInstanceOf(IllegalTransactionStateException.class);

        seedCoordination(500L);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            outboxWriter.enqueue(spec);
            throw new RuntimeException("simulated failure before commit");
        })).hasMessageContaining("simulated failure");

        assertThat(outboxRepository.count()).isZero();
        Long seq = jdbcTemplate.queryForObject(
                "SELECT outbox_sequence FROM workflow_execution_coordination WHERE workflow_id = 500", Long.class);
        assertThat(seq).isEqualTo(0L);
    }

    @Test
    void writer_parallelTransactionsAllocateStrictlyMonotonicAggregateSequenceWithoutGaps() throws Exception {
        long workflowId = 700L;
        seedCoordination(workflowId);

        int parallelTasks = 8;
        ExecutorService pool = Executors.newFixedThreadPool(parallelTasks);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();

        for (int i = 0; i < parallelTasks; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return transactionTemplate.execute(status -> {
                    ExecutionOutboxEvent saved = outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                            TaskCompletedEvent.builder()
                                    .workflowId(workflowId)
                                    .taskKey("task-" + idx)
                                    .success(true)
                                    .generation(1L)
                                    .eventId("ev-par-" + idx)
                                    .build()
                    ));
                    return saved.getAggregateSequence();
                });
            }));
        }

        startGate.countDown();
        List<Long> allocated = new ArrayList<>();
        for (Future<Long> f : futures) {
            allocated.add(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        assertThat(allocated).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);

        Long finalCoordSeq = jdbcTemplate.queryForObject(
                "SELECT outbox_sequence FROM workflow_execution_coordination WHERE workflow_id = ?",
                Long.class, workflowId);
        assertThat(finalCoordSeq).isEqualTo(8L);

        // Also verify advisory-lock fallback when no coordination row exists
        ExecutionOutboxEvent fallback1 = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskStarted(
                        TaskStartedEvent.builder().workflowId(9999L).taskKey("t1").eventId("ev-fb-1").build())));
        ExecutionOutboxEvent fallback2 = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                        TaskCompletedEvent.builder().workflowId(9999L).taskKey("t1").success(true).eventId("ev-fb-2").build())));
        assertThat(fallback1.getAggregateSequence()).isEqualTo(1L);
        assertThat(fallback2.getAggregateSequence()).isEqualTo(2L);
    }

    @Test
    void deadLetteredEventBlocksSameWorkflowSubsequentEventsButDoesNotBlockOtherWorkflows() {
        seedCoordination(100L);
        seedCoordination(200L);

        // Workflow 100: seq=1 task-completed, seq=2 workflow-completed
        transactionTemplate.executeWithoutResult(status -> {
            outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                    TaskCompletedEvent.builder().workflowId(100L).taskKey("t1").success(true).eventId("wf100-seq1").build()));
            outboxWriter.enqueue(ExecutionOutboxSpec.forWorkflowCompleted(
                    WorkflowCompletedEvent.builder().workflowId(100L).success(true).eventId("wf100-seq2").build()));
        });

        // Workflow 200: seq=1 workflow-completed
        transactionTemplate.executeWithoutResult(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forWorkflowCompleted(
                        WorkflowCompletedEvent.builder().workflowId(200L).success(true).eventId("wf200-seq1").build())));

        Instant now = Instant.now();

        // First claim: should claim wf100-seq1 and wf200-seq1 ONLY (wf100-seq2 blocked by seq1)
        List<ExecutionOutboxEvent> batch1 = outboxStore.claimNextBatch("relay-a:1", 10, 60, now);
        assertThat(batch1).extracting(ExecutionOutboxEvent::getEventId)
                .containsExactlyInAnyOrder("wf100-seq1", "wf200-seq1");

        // Mark wf200-seq1 PUBLISHED, and wf100-seq1 DEAD_LETTERED
        ExecutionOutboxEvent wf100Seq1 = batch1.stream().filter(e -> e.getEventId().equals("wf100-seq1")).findFirst().orElseThrow();
        ExecutionOutboxEvent wf200Seq1 = batch1.stream().filter(e -> e.getEventId().equals("wf200-seq1")).findFirst().orElseThrow();
        assertThat(outboxStore.markPublishedFenced(wf200Seq1.getId(), "relay-a:1", now)).isTrue();
        assertThat(outboxStore.markDeadLetteredFenced(wf100Seq1.getId(), "relay-a:1", 10, "poison", now)).isTrue();

        // CRITICAL STEP 33B INVARIANT: wf100-seq2 MUST REMAIN BLOCKED while wf100-seq1 is DEAD_LETTERED!
        List<ExecutionOutboxEvent> blockedBatch = outboxStore.claimNextBatch("relay-a:2", 10, 60, now.plusSeconds(1));
        assertThat(blockedBatch).isEmpty();

        // Replay wf100-seq1 -> becomes PENDING, gets claimed & published -> unblocks wf100-seq2!
        ExecutionOutboxReplayAudit audit = replayService.replayDeadLetteredEvent("wf100-seq1", "ops-user", "fixed downstream");
        assertThat(audit.getReplaySequence()).isEqualTo(1);
        assertThat(audit.getPreviousStatus()).isEqualTo(ExecutionOutboxStatus.DEAD_LETTERED);
        assertThat(audit.getResultingStatus()).isEqualTo(ExecutionOutboxStatus.PENDING);

        List<ExecutionOutboxEvent> batch2 = outboxStore.claimNextBatch("relay-a:3", 10, 60, Instant.now().plusSeconds(1));
        assertThat(batch2).extracting(ExecutionOutboxEvent::getEventId).containsExactly("wf100-seq1");
        assertThat(outboxStore.markPublishedFenced(wf100Seq1.getId(), "relay-a:3", Instant.now().plusSeconds(1))).isTrue();

        List<ExecutionOutboxEvent> batch3 = outboxStore.claimNextBatch("relay-a:4", 10, 60, Instant.now().plusSeconds(2));
        assertThat(batch3).extracting(ExecutionOutboxEvent::getEventId).containsExactly("wf100-seq2");
    }

    @Test
    void multiRelaySkipLockedLeaseExpiryFencedFinalizeAndRetryReleaseStatePreservation() {
        for (long wf = 1; wf <= 4; wf++) {
            seedCoordination(wf);
            final long id = wf;
            transactionTemplate.executeWithoutResult(status ->
                    outboxWriter.enqueue(ExecutionOutboxSpec.forTaskStarted(
                            TaskStartedEvent.builder().workflowId(id).taskKey("t1").eventId("ev-" + id).build())));
        }

        Instant t0 = Instant.now();
        List<ExecutionOutboxEvent> r1 = outboxStore.claimNextBatch("relay-1:a", 2, 60, t0);
        List<ExecutionOutboxEvent> r2 = outboxStore.claimNextBatch("relay-2:a", 2, 60, t0);
        assertThat(r1).hasSize(2);
        assertThat(r2).hasSize(2);
        Set<Long> r1Ids = r1.stream().map(ExecutionOutboxEvent::getId).collect(Collectors.toSet());
        Set<Long> r2Ids = r2.stream().map(ExecutionOutboxEvent::getId).collect(Collectors.toSet());
        assertThat(r1Ids).doesNotContainAnyElementsOf(r2Ids);

        // Lease expires -> relay-3 reclaims r1[0]; stale relay-1 finalize is rejected by fencing!
        ExecutionOutboxEvent target = r1.get(0);
        Instant tExpired = t0.plusSeconds(65);
        List<ExecutionOutboxEvent> reclaimed = outboxStore.claimNextBatch("relay-3:b", 10, 60, tExpired);
        assertThat(reclaimed).extracting(ExecutionOutboxEvent::getId).contains(target.getId());

        assertThat(outboxStore.markPublishedFenced(target.getId(), "relay-1:a", tExpired)).isFalse();
        assertThat(outboxStore.markPublishedFenced(target.getId(), "relay-3:b", tExpired)).isTrue();

        // Release unprocessed preserves PENDING (attempt_count=0) vs RETRY_WAIT (attempt_count>0)
        ExecutionOutboxEvent freshRow = r2.get(0);
        ExecutionOutboxEvent retriedRow = r2.get(1);
        jdbcTemplate.update("UPDATE execution_outbox_events SET attempt_count = 2 WHERE id = ?", retriedRow.getId());

        int released = outboxStore.releaseUnprocessedFenced(
                List.of(freshRow.getId(), retriedRow.getId()), "relay-3:b", tExpired);
        assertThat(released).isEqualTo(2);

        assertThat(outboxRepository.findById(freshRow.getId()).orElseThrow().getStatus())
                .isEqualTo(ExecutionOutboxStatus.PENDING);
        assertThat(outboxRepository.findById(retriedRow.getId()).orElseThrow().getStatus())
                .isEqualTo(ExecutionOutboxStatus.RETRY_WAIT);
    }

    @Test
    void multiReplayAuditPreservedAcrossPublishedRetentionCleanup() {
        seedCoordination(800L);
        ExecutionOutboxEvent ev = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                        TaskCompletedEvent.builder().workflowId(800L).taskKey("t1").success(false).eventId("ev-audit-1").build())));

        Instant now = Instant.now();
        outboxStore.claimNextBatch("r:1", 10, 60, now);
        outboxStore.markDeadLetteredFenced(ev.getId(), "r:1", 10, "err1", now);

        replayService.replayDeadLetteredEvent("ev-audit-1", "alice", "retry 1");
        outboxStore.claimNextBatch("r:2", 10, 60, Instant.now().plusSeconds(1));
        outboxStore.markDeadLetteredFenced(ev.getId(), "r:2", 10, "err2", Instant.now().plusSeconds(1));

        replayService.replayDeadLetteredEvent("ev-audit-1", "bob", "retry 2");
        outboxStore.claimNextBatch("r:3", 10, 60, Instant.now().plusSeconds(2));
        outboxStore.markPublishedFenced(ev.getId(), "r:3", Instant.now().plusSeconds(2));

        // Backdate published_at to 10 days ago and run cleanup
        Instant tenDaysAgo = Instant.now().minus(10, ChronoUnit.DAYS);
        jdbcTemplate.update("UPDATE execution_outbox_events SET published_at = ? WHERE id = ?",
                java.sql.Timestamp.from(tenDaysAgo), ev.getId());

        // Also seed a PENDING row that MUST NOT be deleted
        ExecutionOutboxEvent pendingRow = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskStarted(
                        TaskStartedEvent.builder().workflowId(800L).taskKey("t2").eventId("ev-keep-pending").build())));

        int deleted = cleanupScheduler.purgeExpiredPublishedEvents();
        assertThat(deleted).isEqualTo(1);
        assertThat(outboxRepository.findById(ev.getId())).isEmpty();
        assertThat(outboxRepository.findById(pendingRow.getId())).isPresent();

        // Both replay audit entries survive with outbox_event_id = NULL (ON DELETE SET NULL)
        List<ExecutionOutboxReplayAudit> history = replayService.getReplayHistory("ev-audit-1");
        assertThat(history).hasSize(2);
        assertThat(history).extracting(ExecutionOutboxReplayAudit::getReplaySequence).containsExactly(1, 2);
        assertThat(history).allSatisfy(a -> assertThat(a.getOutboxEventId()).isNull());
    }

    @Test
    @SuppressWarnings("unchecked")
    void relayEndToEndOnPostgresPreservesMdcCorrelationHeadersAndUpdatesMetrics() {
        seedCoordination(900L);
        MDC.put(ExecutionKafkaTracePropagator.MDC_CORRELATION_ID, "corr-pg-900");
        MDC.put(ExecutionKafkaTracePropagator.MDC_EXECUTION_ID, "exec-900");
        try {
            transactionTemplate.executeWithoutResult(status ->
                    outboxWriter.enqueue(ExecutionOutboxSpec.forWorkflowCompleted(
                            WorkflowCompletedEvent.builder().workflowId(900L).workflowName("wf-900").success(true).eventId("ev-pg-900").build())));
        } finally {
            MDC.clear();
        }

        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        ExecutionOutboxMetrics metrics = new ExecutionOutboxMetrics(reg, outboxRepository);
        assertThat(reg.get("orynx.outbox.pending").tag("service", "execution-service").gauge().value()).isEqualTo(1.0);
        assertThat(reg.get("orynx.outbox.oldest_pending.age.seconds").tag("service", "execution-service").gauge().value())
                .isGreaterThanOrEqualTo(0.0);

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        ExecutionOutboxProperties props = new ExecutionOutboxProperties();
        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, props, objectMapper, metrics, Clock.systemUTC(), "pg-relay");

        int published = relay.pollAndDispatch();
        assertThat(published).isEqualTo(1);
        assertThat(reg.get("orynx.outbox.pending").tag("service", "execution-service").gauge().value()).isZero();

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        assertThat(ExecutionKafkaTracePropagator.getHeader(captor.getValue().headers(), ExecutionKafkaTracePropagator.HEADER_CORRELATION_ID))
                .isEqualTo("corr-pg-900");
        assertThat(ExecutionKafkaTracePropagator.getHeader(captor.getValue().headers(), ExecutionKafkaTracePropagator.HEADER_EXECUTION_ID))
                .isEqualTo("exec-900");
        assertThat(ExecutionKafkaTracePropagator.getHeader(captor.getValue().headers(), ExecutionKafkaTracePropagator.HEADER_EVENT_ID))
                .isEqualTo("ev-pg-900");
    }

    @Test
    void p3_checkpointServiceCoCommitsTaskEventsAndSuppressesNoOpRegressionOutboxWrites() {
        long wfId = 1001L;
        seedCoordination(wfId);

        boolean started = taskCheckpointService.markTaskRunning(
                wfId, "t1", "Task 1", "HTTP", 1, null, 1L, "worker-1", 1,
                ExecutionOutboxSpec.forTaskStarted(TaskStartedEvent.builder()
                        .workflowId(wfId).workflowName("wf-1001").taskKey("t1").taskName("Task 1")
                        .generation(1L).eventId("wf:1001:gen:1:task-started:t1").build())
        );
        assertThat(started).isTrue();

        boolean completed = taskCheckpointService.markTaskTerminal(
                wfId, "t1", "Task 1", "HTTP", 1, null,
                TaskCheckpointStatus.COMPLETED, 1L, "worker-1", 1, "{\"ok\":true}", null, null,
                ExecutionOutboxSpec.forTaskCompleted(TaskCompletedEvent.builder()
                        .workflowId(wfId).workflowName("wf-1001").taskKey("t1").taskName("Task 1")
                        .success(true).generation(1L).eventId("wf:1001:gen:1:task-completed:t1").build())
        );
        assertThat(completed).isTrue();

        // Suppressed regression (COMPLETED -> FAILED) must return false and enqueue ZERO outbox rows
        boolean regressed = taskCheckpointService.markTaskTerminal(
                wfId, "t1", "Task 1", "HTTP", 1, null,
                TaskCheckpointStatus.FAILED, 1L, "worker-1", 2, null, "late timeout", null,
                ExecutionOutboxSpec.forTaskCompleted(TaskCompletedEvent.builder()
                        .workflowId(wfId).workflowName("wf-1001").taskKey("t1").taskName("Task 1")
                        .success(false).generation(1L).eventId("wf:1001:gen:1:task-failed-noop:t1").build())
        );
        assertThat(regressed).isFalse();

        // Duplicate start on already COMPLETED task must return false and enqueue ZERO outbox rows
        boolean dupStart = taskCheckpointService.markTaskRunning(
                wfId, "t1", "Task 1", "HTTP", 1, null, 1L, "worker-1", 2,
                ExecutionOutboxSpec.forTaskStarted(TaskStartedEvent.builder()
                        .workflowId(wfId).taskKey("t1").generation(1L).eventId("wf:1001:gen:1:task-started-dup:t1").build())
        );
        assertThat(dupStart).isFalse();

        List<ExecutionOutboxEvent> rows = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("1001");
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(ExecutionOutboxEvent::getTopic).containsExactly("task-started", "task-completed");
        assertThat(rows).extracting(ExecutionOutboxEvent::getAggregateSequence).containsExactly(1L, 2L);
        assertThat(checkpointRepository.findByWorkflowIdAndTaskKey(wfId, "t1").orElseThrow().getStatus())
                .isEqualTo(TaskCheckpointStatus.COMPLETED);
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
        verify(kafkaTemplate, never()).send(anyString(), anyString(), any());
    }

    @Test
    void p3_coordinationServiceCoCommitsCompletionAndPauseWhileFencedWorkerWritesNothing() {
        long wfId = 1002L;
        seedCoordination(wfId);

        // Stale/fenced worker cannot markCompleted and must NOT enqueue any outbox row
        assertThatThrownBy(() -> coordinationService.markCompleted(
                wfId, 1L, "wrong-worker", true,
                ExecutionOutboxSpec.forWorkflowCompleted(WorkflowCompletedEvent.builder()
                        .workflowId(wfId).workflowName("wf-1002").success(true).generation(1L)
                        .eventId("wf:1002:gen:1:fenced").build())
        )).isInstanceOf(StaleWorkerExecutionException.class);
        assertThat(outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("1002")).isEmpty();

        // Authorized worker marks PAUSED atomically with outbox event
        coordinationService.markPaused(
                wfId, 1L, "worker-1", 2,
                ExecutionOutboxSpec.forWorkflowExecutionPaused(WorkflowExecutionPausedEvent.builder()
                        .workflowId(wfId).workflowName("wf-1002").lastCompletedExecutionOrder(2)
                        .generation(1L).eventId("wf:1002:gen:1:workflow-paused").build())
        );

        assertThat(coordinationRepository.findById(wfId).orElseThrow().getStatus())
                .isEqualTo(ExecutionCoordinationStatus.PAUSED);
        List<ExecutionOutboxEvent> rows = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("1002");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getTopic()).isEqualTo("workflow-execution-paused");
    }

    @Test
    void p3_recoveryScannerAtomicallyEnqueuesFailureForExceededAttemptsAndMissingPayload() {
        // Case 1: Exceeded max recovery attempts
        long wfExceeded = 1003L;
        Instant expired = Instant.now().minusSeconds(120);
        WorkflowExecutionCoordination c1 = coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                .workflowId(wfExceeded)
                .workflowName("wf-exceeded")
                .status(ExecutionCoordinationStatus.RUNNING)
                .instanceId("dead-worker")
                .acquiredAt(expired)
                .updatedAt(expired)
                .leaseExpiresAt(expired)
                .generation(2L)
                .recoveryAttempts(10)
                .build());

        recoveryScanner.recoverExecution(c1);

        assertThat(coordinationRepository.findById(wfExceeded).orElseThrow().getStatus())
                .isEqualTo(ExecutionCoordinationStatus.FAILED);
        List<ExecutionOutboxEvent> exceededRows = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("1003");
        assertThat(exceededRows).hasSize(1);
        assertThat(exceededRows.get(0).getTopic()).isEqualTo("workflow-completed");
        assertThat(exceededRows.get(0).getPayloadJson()).contains("\"success\":false");

        // Case 2: Reclaimed with missing payload -> atomic markCompleted(false, spec)
        long wfNoPayload = 1004L;
        WorkflowExecutionCoordination c2 = coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                .workflowId(wfNoPayload)
                .workflowName("wf-nopayload")
                .status(ExecutionCoordinationStatus.RUNNING)
                .instanceId("dead-worker")
                .acquiredAt(expired)
                .updatedAt(expired)
                .leaseExpiresAt(expired)
                .generation(1L)
                .recoveryAttempts(0)
                .payloadJson(null)
                .build());

        recoveryScanner.recoverExecution(c2);

        assertThat(coordinationRepository.findById(wfNoPayload).orElseThrow().getStatus())
                .isEqualTo(ExecutionCoordinationStatus.FAILED);
        List<ExecutionOutboxEvent> noPayloadRows = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("1004");
        assertThat(noPayloadRows).hasSize(1);
        assertThat(noPayloadRows.get(0).getTopic()).isEqualTo("workflow-completed");
        assertThat(noPayloadRows.get(0).getPayloadJson()).contains("\"success\":false");

        // Zero direct Kafka sends in both recovery paths!
        verify(kafkaTemplate, never()).send(anyString(), anyString(), any());
    }

    @Test
    void remediation_realParallelDagExecutionCommitsMonotonicOutboxSequenceWithZeroDirectKafkaSends() {
        long wfId = 2000L;
        seedCoordination(wfId);

        WorkflowExecutionRequestEvent dagEvent = WorkflowExecutionRequestEvent.builder()
                .workflowId(wfId)
                .workflowName("diamond-dag-wf")
                .generation(1L)
                .executionMode("INITIAL")
                .eventId("req-2000")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("start").name("Start").taskType("ECHO")
                                .executionOrder(1).maxRetries(0).config(java.util.Map.of("message", "start")).build(),
                        TaskExecutionRequest.builder().taskKey("branchA").name("Branch A").taskType("ECHO")
                                .dependsOn(List.of("start")).executionOrder(2).maxRetries(0)
                                .config(java.util.Map.of("message", "branchA")).build(),
                        TaskExecutionRequest.builder().taskKey("branchB").name("Branch B").taskType("ECHO")
                                .dependsOn(List.of("start")).executionOrder(3).maxRetries(0)
                                .config(java.util.Map.of("message", "branchB")).build(),
                        TaskExecutionRequest.builder().taskKey("join").name("Join").taskType("ECHO")
                                .dependsOn(List.of("branchA", "branchB")).executionOrder(4).maxRetries(0)
                                .config(java.util.Map.of("message", "join")).build()
                ))
                .build();

        dagExecutionCoordinator.executeDag(dagEvent, 1L, "worker-1");

        assertThat(coordinationRepository.findById(wfId).orElseThrow().getStatus())
                .isEqualTo(ExecutionCoordinationStatus.COMPLETED);
        assertThat(checkpointRepository.findByWorkflowId(wfId))
                .hasSize(4)
                .allSatisfy(cp -> assertThat(cp.getStatus()).isEqualTo(TaskCheckpointStatus.COMPLETED));

        List<ExecutionOutboxEvent> rows = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc(String.valueOf(wfId));
        assertThat(rows).hasSize(9); // 4 task-started + 4 task-completed + 1 workflow-completed
        assertThat(rows).extracting(ExecutionOutboxEvent::getAggregateSequence)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        assertThat(rows.get(8).getTopic()).isEqualTo("workflow-completed");
        assertThat(rows.get(8).getPayloadJson()).contains("\"success\":true");

        // Zero direct Kafka publishes — 100% atomic outbox capture
        verify(kafkaTemplate, never()).send(anyString(), anyString(), any());
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void remediation_failClosedDrainModeBlocksIntakeRecoveryAndStateMutationsWhileRelayDrains() {
        long wfDrain = 2001L;
        long wfBlocked = 2002L;
        long wfAbandoned = 2003L;
        seedCoordination(wfDrain);
        seedCoordination(wfBlocked);

        // Seed 1 pending event to drain on wfDrain, and 1 DEAD_LETTERED + 1 blocked PENDING on wfBlocked
        transactionTemplate.executeWithoutResult(status -> {
            outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                    TaskCompletedEvent.builder().workflowId(wfDrain).taskKey("t1").success(true).eventId("drain-ev-1").build()));
            ExecutionOutboxEvent dlq = outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                    TaskCompletedEvent.builder().workflowId(wfBlocked).taskKey("t1").success(true).eventId("blocked-dlq").build()));
            outboxWriter.enqueue(ExecutionOutboxSpec.forWorkflowCompleted(
                    WorkflowCompletedEvent.builder().workflowId(wfBlocked).success(true).eventId("blocked-wf-done").build()));
            jdbcTemplate.update("UPDATE execution_outbox_events SET status = 'DEAD_LETTERED' WHERE id = ?", dlq.getId());
        });

        Instant expired = Instant.now().minusSeconds(120);
        coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                .workflowId(wfAbandoned).workflowName("wf-abandoned").status(ExecutionCoordinationStatus.RUNNING)
                .instanceId("dead-worker").acquiredAt(expired).updatedAt(expired).leaseExpiresAt(expired)
                .generation(1L).recoveryAttempts(10).build());

        outboxProperties.setWriteEnabled(false);
        try {
            // 1. ExecutionRequestConsumer refuses intake without acknowledging offset
            Acknowledgment ack = mock(Acknowledgment.class);
            WorkflowExecutionRequestEvent req = WorkflowExecutionRequestEvent.builder()
                    .workflowId(2099L).workflowName("new-wf").generation(1L).build();
            assertThatThrownBy(() -> executionRequestConsumer.consume(req, ack))
                    .isInstanceOf(ExecutionOutboxDisabledException.class);
            verify(ack, never()).acknowledge();

            // 2. ExecutionRecoveryScanner pauses cleanly in drain mode
            recoveryScanner.scanAndRecoverAbandonedExecutions();
            assertThat(coordinationRepository.findById(wfAbandoned).orElseThrow().getStatus())
                    .isEqualTo(ExecutionCoordinationStatus.RUNNING);

            // 3. TaskCheckpointService fails closed and rolls back checkpoint mutation
            assertThatThrownBy(() -> taskCheckpointService.markTaskRunning(
                    wfDrain, "t2", "Task 2", "LOG", 2, null, 1L, "worker-1", 1,
                    ExecutionOutboxSpec.forTaskStarted(TaskStartedEvent.builder()
                            .workflowId(wfDrain).taskKey("t2").generation(1L).eventId("drain-fail-t2").build())
            )).isInstanceOf(ExecutionOutboxDisabledException.class);
            assertThat(checkpointRepository.findByWorkflowIdAndTaskKey(wfDrain, "t2")).isEmpty();

            // 4. ExecutionCoordinationService fails closed and rolls back coordination mutation
            assertThatThrownBy(() -> coordinationService.markCompleted(
                    wfBlocked, 1L, "worker-1", true,
                    ExecutionOutboxSpec.forWorkflowCompleted(WorkflowCompletedEvent.builder()
                            .workflowId(wfBlocked).success(true).generation(1L).eventId("bypass-attempt").build())
            )).isInstanceOf(ExecutionOutboxDisabledException.class);
            assertThat(coordinationRepository.findById(wfBlocked).orElseThrow().getStatus())
                    .isEqualTo(ExecutionCoordinationStatus.RUNNING);

            // 5. Zero direct Kafka fallback sends occurred
            verify(kafkaTemplate, never()).send(anyString(), anyString(), any());

            // 6. Relay STILL drains existing eligible rows while DEAD_LETTERED barrier holds on wfBlocked
            when(kafkaTemplate.send(any(ProducerRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
            ExecutionOutboxProperties relayProps = new ExecutionOutboxProperties();
            relayProps.setWriteEnabled(false);
            relayProps.setRelayEnabled(true);
            ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                    outboxStore, kafkaTemplate, relayProps, objectMapper, null, Clock.systemUTC(), "drain-relay");

            int drained = relay.pollAndDispatch();
            assertThat(drained).isEqualTo(1);
            assertThat(outboxRepository.findByEventId("drain-ev-1").orElseThrow().getStatus())
                    .isEqualTo(ExecutionOutboxStatus.PUBLISHED);
            assertThat(outboxRepository.findByEventId("blocked-wf-done").orElseThrow().getStatus())
                    .isEqualTo(ExecutionOutboxStatus.PENDING);
        } finally {
            outboxProperties.setWriteEnabled(true);
        }
    }

    @Test
    void remediation_relayGlobalFairnessDoesNotStarveHighSequenceWorkflowBehindNewWorkflows() {
        long wfLong = 3001L;
        long wfNew = 3002L;
        seedCoordination(wfLong);
        seedCoordination(wfNew);

        // Advance wfLong outbox_sequence to 49 so its next event is seq=50 (inserted FIRST -> lower id)
        jdbcTemplate.update("UPDATE workflow_execution_coordination SET outbox_sequence = 49 WHERE workflow_id = ?", wfLong);

        ExecutionOutboxEvent highSeqOlder = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskCompleted(
                        TaskCompletedEvent.builder().workflowId(wfLong).taskKey("t50").success(true).eventId("wf3001-seq50").build())));
        ExecutionOutboxEvent lowSeqNewer = transactionTemplate.execute(status ->
                outboxWriter.enqueue(ExecutionOutboxSpec.forTaskStarted(
                        TaskStartedEvent.builder().workflowId(wfNew).taskKey("t1").eventId("wf3002-seq1").build())));

        assertThat(highSeqOlder.getAggregateSequence()).isEqualTo(50L);
        assertThat(lowSeqNewer.getAggregateSequence()).isEqualTo(1L);
        assertThat(highSeqOlder.getId()).isLessThan(lowSeqNewer.getId());

        // Claim batchSize=1: fair FIFO by id ASC must claim wfLong (seq=50, lower id) FIRST!
        List<ExecutionOutboxEvent> first = outboxStore.claimNextBatch("fair-relay:1", 1, 60, Instant.now());
        assertThat(first).extracting(ExecutionOutboxEvent::getEventId).containsExactly("wf3001-seq50");

        List<ExecutionOutboxEvent> second = outboxStore.claimNextBatch("fair-relay:2", 1, 60, Instant.now());
        assertThat(second).extracting(ExecutionOutboxEvent::getEventId).containsExactly("wf3002-seq1");
    }

    @Test
    void remediation_unfencedMarkCompletedGuardsAllTerminalStatesWithZeroSpuriousOutboxWrites() {
        List<ExecutionCoordinationStatus> terminals = List.of(
                ExecutionCoordinationStatus.COMPLETED,
                ExecutionCoordinationStatus.FAILED,
                ExecutionCoordinationStatus.CANCELLED
        );
        long wfBase = 4000L;
        for (int i = 0; i < terminals.size(); i++) {
            long wfId = wfBase + i;
            ExecutionCoordinationStatus terminal = terminals.get(i);
            Instant now = Instant.now();
            coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                    .workflowId(wfId).workflowName("wf-" + wfId).status(terminal)
                    .instanceId("worker-1").acquiredAt(now).updatedAt(now).generation(1L).recoveryAttempts(0).build());

            coordinationService.markCompleted(
                    wfId, false,
                    ExecutionOutboxSpec.forWorkflowCompleted(WorkflowCompletedEvent.builder()
                            .workflowId(wfId).workflowName("wf-" + wfId).success(false).generation(1L)
                            .eventId("spurious-" + wfId).build())
            );

            assertThat(coordinationRepository.findById(wfId).orElseThrow().getStatus()).isEqualTo(terminal);
            assertThat(outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc(String.valueOf(wfId))).isEmpty();
        }
    }

    private void seedCoordination(long workflowId) {
        Instant now = Instant.now();
        coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                .workflowId(workflowId)
                .workflowName("wf-" + workflowId)
                .status(ExecutionCoordinationStatus.RUNNING)
                .instanceId("worker-1")
                .acquiredAt(now)
                .updatedAt(now)
                .leaseExpiresAt(now.plusSeconds(60))
                .generation(1L)
                .recoveryAttempts(0)
                .build());
    }
}
