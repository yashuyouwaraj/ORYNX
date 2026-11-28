package com.orynx.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.config.OrchestratorSchemaInvariantVerifier;
import com.orynx.orchestrator.event.dto.WorkflowCancelledEvent;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.*;
import com.orynx.orchestrator.outbox.*;
import com.orynx.orchestrator.workflow.*;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Step 33A: PostgreSQL 17 Testcontainers verification for orchestrator transactional outbox:
 * Flyway V1->V2, schema invariants, real WorkflowService lifecycle wiring (start/pause/resume/
 * cancel/retry), WorkflowEventPublisher afterCommit suppression on rollback, Propagation.MANDATORY
 * enforcement, per-workflow head-of-line ordering, concurrent SKIP LOCKED relays, stale-lease
 * recovery & fenced finalize, retry-state preservation on batch release, multi-replay audit &
 * rollback metric safety, retention cleanup, drain-mode rollback, and Kafka outage/recovery.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        OrchestratorSchemaInvariantVerifier.class,
        OutboxProperties.class,
        OrchestratorOutboxStore.class,
        OutboxWriter.class,
        OutboxReplayService.class,
        WorkflowEventPublisher.class,
        WorkflowService.class,
        Step33aOrchestratorOutboxPostgreSqlTest.TestBeans.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step33aOrchestratorOutboxPostgreSqlTest {

    @TestConfiguration
    static class TestBeans {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean SimpleMeterRegistry meterRegistry() { return new SimpleMeterRegistry(); }
        @Bean OutboxMetrics outboxMetrics(SimpleMeterRegistry registry, OrchestratorOutboxRepository repo) {
            return new OutboxMetrics(registry, repo);
        }
        @Bean SimpMessagingTemplate simpMessagingTemplate() { return mock(SimpMessagingTemplate.class); }
        @Bean KafkaProducer kafkaProducer() { return mock(KafkaProducer.class); }
        @Bean WorkflowExecutionEngine workflowExecutionEngine() { return mock(WorkflowExecutionEngine.class); }
        @Bean ExecutionRequestProducer executionRequestProducer() { return mock(ExecutionRequestProducer.class); }
        @Bean WorkflowCancellationProducer workflowCancellationProducer() { return mock(WorkflowCancellationProducer.class); }
        @Bean WorkflowPauseProducer workflowPauseProducer() { return mock(WorkflowPauseProducer.class); }
        @Bean WorkflowResumeProducer workflowResumeProducer() { return mock(WorkflowResumeProducer.class); }
    }

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step33a_outbox")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private OrchestratorSchemaInvariantVerifier invariantVerifier;
    @Autowired private OrchestratorOutboxRepository outboxRepository;
    @Autowired private OrchestratorOutboxReplayAuditRepository replayAuditRepository;
    @Autowired private OrchestratorOutboxStore outboxStore;
    @Autowired private OutboxProperties outboxProperties;
    @Autowired private OutboxWriter outboxWriter;
    @Autowired private OutboxReplayService replayService;
    @Autowired private WorkflowService workflowService;
    @Autowired private WorkflowRepository workflowRepository;
    @Autowired private WorkflowExecutionRepository workflowExecutionRepository;
    @Autowired private WorkflowTaskRepository workflowTaskRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SimpleMeterRegistry meterRegistry;
    @Autowired private SimpMessagingTemplate simpMessagingTemplate;
    @Autowired private KafkaProducer kafkaProducer;
    @Autowired private ExecutionRequestProducer executionRequestProducer;
    @Autowired private WorkflowCancellationProducer workflowCancellationProducer;
    @Autowired private WorkflowPauseProducer workflowPauseProducer;
    @Autowired private WorkflowResumeProducer workflowResumeProducer;

    private TransactionTemplate txTemplate;

    @BeforeEach
    void resetState() {
        txTemplate = new TransactionTemplate(transactionManager);
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_events");
        jdbcTemplate.execute("DELETE FROM workflow_executions");
        jdbcTemplate.execute("DELETE FROM workflow_tasks");
        jdbcTemplate.execute("DELETE FROM workflows");
        outboxProperties.setWriteEnabled(true);
        outboxProperties.setRelayEnabled(true);
        outboxProperties.getRelay().setMaxAttempts(3);
        reset(simpMessagingTemplate, kafkaProducer, executionRequestProducer,
                workflowCancellationProducer, workflowPauseProducer, workflowResumeProducer);
    }

    private OrchestratorOutboxEvent enqueueInTx(
            String eventId, Long wfId, String eventType, String topic, Object payload) {
        return txTemplate.execute(status -> outboxWriter.enqueue(eventId, wfId, eventType, topic, payload));
    }

    @Test
    void flywayV2AndSchemaInvariantsPassOnPostgreSql17() {
        invariantVerifier.verify();
        Integer v2Count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history_orchestrator WHERE version = '2' AND success = true",
                Integer.class
        );
        assertThat(v2Count).isEqualTo(1);
    }

    @Test
    void outboxWriterEnforcesMandatoryTransactionPropagation() {
        assertThatThrownBy(() -> outboxWriter.enqueue(
                "no-tx-evt", 1L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(1L).workflowName("w").eventId("no-tx-evt").generation(1L).build()
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void realWorkflowServiceLifecycleOperationsCommitAtomicallyToOutboxAndEmitAfterCommitStomp() {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step33A-Lifecycle");
        req.setGoal("Verify full outbox wiring");

        // 1. createWorkflow -> afterCommit workflow-created & STOMP
        Workflow created = workflowService.createWorkflow(req, 42L);
        assertThat(created.getId()).isNotNull();
        verify(kafkaProducer, times(1)).publishWorkflowCreatedEvent(any());
        verify(simpMessagingTemplate, atLeastOnce()).convertAndSend(eq("/topic/workflows/" + created.getId()), any(Object.class));

        // 2. startWorkflow -> outbox workflow-execution (gen 1), direct producer NOT called
        workflowService.startWorkflow(created.getId(), 42L);
        verifyNoInteractions(executionRequestProducer);

        // 3. pauseWorkflow -> outbox workflow-paused (gen 1)
        workflowService.pauseWorkflow(created.getId(), 42L);
        verifyNoInteractions(workflowPauseProducer);

        // 4. resumeWorkflow -> outbox workflow-resumed (gen 2) + workflow-execution (gen 2)
        workflowService.resumeWorkflow(created.getId(), 42L);
        verifyNoInteractions(workflowResumeProducer);
        verifyNoInteractions(executionRequestProducer);

        // 5. cancelWorkflow -> outbox workflow-cancelled (gen 2)
        workflowService.cancelWorkflow(created.getId(), 42L);
        verifyNoInteractions(workflowCancellationProducer);

        List<OrchestratorOutboxEvent> rows = outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(created.getId()));
        assertThat(rows).extracting(OrchestratorOutboxEvent::getEventType).containsExactly(
                "WorkflowExecutionRequestEvent",
                "WorkflowPausedEvent",
                "WorkflowResumedEvent",
                "WorkflowExecutionRequestEvent",
                "WorkflowCancelledEvent"
        );
        assertThat(rows.get(0).getPayloadJson()).contains("\"generation\":1");
        assertThat(rows.get(1).getPayloadJson()).contains("\"generation\":1");
        assertThat(rows.get(2).getPayloadJson()).contains("\"generation\":2");
        assertThat(rows.get(3).getPayloadJson()).contains("\"generation\":2");
        assertThat(rows.get(4).getPayloadJson()).contains("\"generation\":2");

        // 6. retryWorkflow on a FAILED workflow -> outbox workflow-execution (gen 2)
        CreateWorkflowRequest retryReq = new CreateWorkflowRequest();
        retryReq.setName("Step33A-Retry");
        retryReq.setGoal("Verify retry outbox");
        Workflow retryWf = workflowService.createWorkflow(retryReq, 42L);
        workflowService.startWorkflow(retryWf.getId(), 42L);
        jdbcTemplate.update("UPDATE workflows SET status = 'FAILED' WHERE id = ?", retryWf.getId());
        jdbcTemplate.update("UPDATE workflow_executions SET status = 'FAILED' WHERE workflow_id = ?", retryWf.getId());

        workflowService.retryWorkflow(retryWf.getId(), 42L);
        List<OrchestratorOutboxEvent> retryRows = outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(retryWf.getId()));
        assertThat(retryRows).hasSize(2);
        assertThat(retryRows.get(1).getPayloadJson()).contains("\"executionMode\":\"RETRY\"").contains("\"generation\":2");
    }

    @Test
    void realWorkflowServiceRollbackSuppressesOutboxAndStompAndWriteDisabledBypassesOutbox() {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step33A-Rollback");
        req.setGoal("Verify rollback");
        Workflow wf = workflowService.createWorkflow(req, 42L);
        reset(simpMessagingTemplate, executionRequestProducer);

        // Force rollback around real WorkflowService.startWorkflow -> 0 outbox rows, status stays CREATED, 0 STOMP sends
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            workflowService.startWorkflow(wf.getId(), 42L);
            throw new RuntimeException("Simulated post-start failure");
        })).hasMessageContaining("Simulated post-start failure");

        assertThat(workflowRepository.findById(wf.getId()).orElseThrow().getStatus()).isEqualTo(WorkflowStatus.CREATED);
        assertThat(outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(wf.getId()))).isEmpty();
        verifyNoInteractions(simpMessagingTemplate);

        // With writeEnabled=false, WorkflowService bypasses outbox and invokes direct Kafka producer
        outboxProperties.setWriteEnabled(false);
        workflowService.startWorkflow(wf.getId(), 42L);
        verify(executionRequestProducer, times(1)).publishExecutionRequest(any());
        assertThat(outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(wf.getId()))).isEmpty();
    }

    @Test
    void failFastBatchReleasePreservesRetryWaitStatusAndAttemptCountForPreviouslyRetriedRows() {
        OrchestratorOutboxEvent fresh = enqueueInTx("rel-fresh", 801L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(801L).workflowName("w1").eventId("rel-fresh").generation(1L).build());
        OrchestratorOutboxEvent retried = enqueueInTx("rel-retried", 802L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(802L).workflowName("w2").eventId("rel-retried").generation(1L).build());

        // Mark second row as previously retried (RETRY_WAIT, attempt_count=2, due now)
        jdbcTemplate.update(
                "UPDATE orchestrator_outbox_events SET status = 'RETRY_WAIT', attempt_count = 2, next_attempt_at = NOW() - INTERVAL '5 seconds' WHERE id = ?",
                retried.getId()
        );

        Instant now = Instant.now().plusSeconds(1);
        List<OrchestratorOutboxEvent> claimed = outboxStore.claimNextBatch("relay-rel:t1", 10, 60, now);
        assertThat(claimed).hasSize(2);

        int released = outboxStore.releaseUnprocessedFenced(List.of(fresh.getId(), retried.getId()), "relay-rel:t1", now);
        assertThat(released).isEqualTo(2);

        OrchestratorOutboxEvent freshAfter = outboxRepository.findById(fresh.getId()).orElseThrow();
        OrchestratorOutboxEvent retriedAfter = outboxRepository.findById(retried.getId()).orElseThrow();

        assertThat(freshAfter.getStatus()).isEqualTo(OutboxEventStatus.PENDING);
        assertThat(freshAfter.getAttemptCount()).isZero();
        assertThat(retriedAfter.getStatus()).isEqualTo(OutboxEventStatus.RETRY_WAIT);
        assertThat(retriedAfter.getAttemptCount()).isEqualTo(2);
    }

    @Test
    void perWorkflowHeadOfLineOrderingBlocksSameWorkflowButAllowsOtherWorkflows() {
        enqueueInTx("wf100-e1", 100L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(100L).workflowName("w1").eventId("wf100-e1").generation(1L).build());
        enqueueInTx("wf100-e2", 100L, "WorkflowCancelledEvent", "workflow-cancelled",
                WorkflowCancelledEvent.builder().workflowId(100L).workflowName("w1").eventId("wf100-e2").generation(1L).build());
        enqueueInTx("wf200-e1", 200L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(200L).workflowName("w2").eventId("wf200-e1").generation(1L).build());

        Instant now = Instant.now().plusSeconds(1);
        List<OrchestratorOutboxEvent> batch1 = outboxStore.claimNextBatch("relay-A:1", 10, 60, now);

        assertThat(batch1).extracting(OrchestratorOutboxEvent::getEventId)
                .containsExactly("wf100-e1", "wf200-e1");

        List<OrchestratorOutboxEvent> batch2 = outboxStore.claimNextBatch("relay-B:1", 10, 60, now);
        assertThat(batch2).isEmpty();

        assertThat(outboxStore.markRetryWaitFenced(batch1.get(0).getId(), "relay-A:1", 1,
                now.plusSeconds(30), "broker timeout", now)).isTrue();
        assertThat(outboxStore.claimNextBatch("relay-B:1", 10, 60, now)).isEmpty();

        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED' WHERE id = ?",
                batch1.get(0).getId());
        List<OrchestratorOutboxEvent> batch3 = outboxStore.claimNextBatch("relay-B:2", 10, 60, now);
        assertThat(batch3).extracting(OrchestratorOutboxEvent::getEventId)
                .containsExactly("wf100-e2");
    }

    @Test
    void concurrentRelaysClaimDisjointRowsWithSkipLocked() throws Exception {
        for (long wfId = 1; wfId <= 12; wfId++) {
            enqueueInTx("conc-wf-" + wfId, wfId, "WorkflowPausedEvent", "workflow-paused",
                    WorkflowPausedEvent.builder().workflowId(wfId).workflowName("w").eventId("conc-wf-" + wfId).generation(1L).build());
        }

        Instant now = Instant.now().plusSeconds(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        try {
            Callable<List<OrchestratorOutboxEvent>> claimA = () -> {
                startLatch.await(5, TimeUnit.SECONDS);
                return outboxStore.claimNextBatch("relay-A:1", 6, 60, now);
            };
            Callable<List<OrchestratorOutboxEvent>> claimB = () -> {
                startLatch.await(5, TimeUnit.SECONDS);
                return outboxStore.claimNextBatch("relay-B:1", 6, 60, now);
            };
            Future<List<OrchestratorOutboxEvent>> fA = pool.submit(claimA);
            Future<List<OrchestratorOutboxEvent>> fB = pool.submit(claimB);
            startLatch.countDown();

            List<OrchestratorOutboxEvent> a = fA.get(10, TimeUnit.SECONDS);
            List<OrchestratorOutboxEvent> b = fB.get(10, TimeUnit.SECONDS);

            Set<Long> idsA = new HashSet<>(a.stream().map(OrchestratorOutboxEvent::getId).toList());
            Set<Long> idsB = new HashSet<>(b.stream().map(OrchestratorOutboxEvent::getId).toList());
            assertThat(idsA).doesNotContainAnyElementsOf(idsB);
            assertThat(idsA.size() + idsB.size()).isEqualTo(12);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void staleLeaseRecoveryAndFencedFinalizationPreventSplitBrainOverwrite() {
        enqueueInTx("lease-evt-1", 500L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(500L).workflowName("w").eventId("lease-evt-1").generation(1L).build());

        Instant t0 = Instant.now().plusSeconds(1);
        List<OrchestratorOutboxEvent> claimedA = outboxStore.claimNextBatch("relay-A:tok1", 10, 10, t0);
        assertThat(claimedA).hasSize(1);
        long rowId = claimedA.get(0).getId();

        Instant t1 = t0.plusSeconds(20);
        List<OrchestratorOutboxEvent> reclaimedB = outboxStore.claimNextBatch("relay-A:tok2", 10, 60, t1);
        assertThat(reclaimedB).hasSize(1);
        assertThat(reclaimedB.get(0).getLockedBy()).isEqualTo("relay-A:tok2");

        // Stale token even from same relay prefix MUST be fenced
        assertThat(outboxStore.markPublishedFenced(rowId, "relay-A:tok1", t1)).isFalse();
        assertThat(outboxStore.markPublishedFenced(rowId, "relay-A:tok2", t1)).isTrue();
    }

    @Test
    void multiReplayAuditSurvivesRetentionCleanupAndRolledBackReplayDoesNotIncrementMetric() {
        OrchestratorOutboxEvent dlEvent = enqueueInTx("dl-evt-1", 600L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(600L).workflowName("w").eventId("dl-evt-1").generation(1L).build());
        enqueueInTx("active-pending", 601L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(601L).workflowName("w").eventId("active-pending").generation(1L).build());

        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED', attempt_count = 3 WHERE id = ?", dlEvent.getId());

        double beforeCount = meterRegistry.counter("orynx.outbox.replay.total",
                "service", "orchestrator-service", "topic", "workflow-paused").count();

        // Rolled-back replay MUST NOT increment replay metric or persist audit
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            replayService.replayDeadLetteredEvent("dl-evt-1", "charlie", "will roll back");
            throw new RuntimeException("Simulated replay rollback");
        })).hasMessageContaining("Simulated replay rollback");

        assertThat(meterRegistry.counter("orynx.outbox.replay.total",
                "service", "orchestrator-service", "topic", "workflow-paused").count()).isEqualTo(beforeCount);
        assertThat(replayService.getReplayHistory("dl-evt-1")).isEmpty();

        // First committed replay
        OrchestratorOutboxReplayAudit audit1 = replayService.replayDeadLetteredEvent("dl-evt-1", "alice", "Kafka recovered #1");
        assertThat(audit1.getReplaySequence()).isEqualTo(1);
        assertThat(meterRegistry.counter("orynx.outbox.replay.total",
                "service", "orchestrator-service", "topic", "workflow-paused").count()).isEqualTo(beforeCount + 1.0);

        // Second committed replay
        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED', attempt_count = 3 WHERE id = ?", dlEvent.getId());
        OrchestratorOutboxReplayAudit audit2 = replayService.replayDeadLetteredEvent("dl-evt-1", "bob", "Kafka recovered #2");
        assertThat(audit2.getReplaySequence()).isEqualTo(2);

        Instant oldPublished = Instant.now().minus(10, ChronoUnit.DAYS);
        jdbcTemplate.update(
                "UPDATE orchestrator_outbox_events SET status = 'PUBLISHED', published_at = ? WHERE id = ?",
                java.sql.Timestamp.from(oldPublished), dlEvent.getId()
        );

        OutboxCleanupScheduler cleanup = new OutboxCleanupScheduler(outboxStore, outboxProperties, Clock.systemUTC());
        assertThat(cleanup.purgeExpiredPublishedEvents()).isEqualTo(1);

        assertThat(outboxRepository.findByEventId("dl-evt-1")).isEmpty();
        assertThat(outboxRepository.findByEventId("active-pending")).isPresent();
        List<OrchestratorOutboxReplayAudit> survivedHistory = replayService.getReplayHistory("dl-evt-1");
        assertThat(survivedHistory).hasSize(2);
        assertThat(survivedHistory).allSatisfy(a -> assertThat(a.getOutboxEventId()).isNull());
    }

    @Test
    @SuppressWarnings("unchecked")
    void kafkaOutageRetriesAndAutoRecoversAndDrainModeRollbackDrainsPendingRows() {
        enqueueInTx("outage-evt-1", 700L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(700L).workflowName("w").eventId("outage-evt-1").generation(1L).build());

        AtomicBoolean brokerUp = new AtomicBoolean(false);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            if (!brokerUp.get()) {
                return CompletableFuture.failedFuture(new TimeoutException("Broker down"));
            }
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });

        OrchestratorOutboxRelay relayOutage = new OrchestratorOutboxRelay(
                outboxStore, kafkaTemplate, outboxProperties, objectMapper, null,
                Clock.fixed(Instant.now().plusSeconds(1), ZoneOffset.UTC), "relay-outage");
        assertThat(relayOutage.pollAndDispatch()).isZero();
        OrchestratorOutboxEvent afterOutage = outboxRepository.findByEventId("outage-evt-1").orElseThrow();
        assertThat(afterOutage.getStatus()).isEqualTo(OutboxEventStatus.RETRY_WAIT);
        assertThat(afterOutage.getAttemptCount()).isEqualTo(1);

        outboxProperties.setWriteEnabled(false);
        outboxProperties.setRelayEnabled(true);
        brokerUp.set(true);

        OrchestratorOutboxRelay relayRecovery = new OrchestratorOutboxRelay(
                outboxStore, kafkaTemplate, outboxProperties, objectMapper, null,
                Clock.fixed(afterOutage.getNextAttemptAt().plusSeconds(2), ZoneOffset.UTC), "relay-recovery");
        assertThat(relayRecovery.pollAndDispatch()).isEqualTo(1);

        OrchestratorOutboxEvent afterRecovery = outboxRepository.findByEventId("outage-evt-1").orElseThrow();
        assertThat(afterRecovery.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHED);
        assertThat(afterRecovery.getPublishedAt()).isNotNull();
    }
}
