package com.orynx.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.config.OrchestratorSchemaInvariantVerifier;
import com.orynx.orchestrator.event.dto.WorkflowCancelledEvent;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import com.orynx.orchestrator.outbox.*;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Step 33A: PostgreSQL 17 Testcontainers verification for orchestrator transactional outbox:
 * Flyway V1->V2, schema invariants, rollback atomicity, per-workflow head-of-line ordering,
 * concurrent SKIP LOCKED relays, stale-lease recovery & fenced finalize, DEAD_LETTERED unblock,
 * multi-replay audit & PUBLISHED retention cleanup, drain-mode rollback, and Kafka outage/recovery.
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
        OutboxReplayService.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step33aOrchestratorOutboxPostgreSqlTest {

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

    @Autowired
    private OrchestratorSchemaInvariantVerifier invariantVerifier;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private OrchestratorOutboxReplayAuditRepository replayAuditRepository;

    @Autowired
    private OrchestratorOutboxStore outboxStore;

    @Autowired
    private OutboxProperties outboxProperties;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OutboxReplayService replayService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OutboxWriter outboxWriter;

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_events");
        outboxProperties.setWriteEnabled(true);
        outboxProperties.setRelayEnabled(true);
        outboxProperties.getRelay().setMaxAttempts(3);
        outboxWriter = new OutboxWriter(outboxRepository, outboxProperties, objectMapper, null);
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
    void transactionRollbackAtomicallyRollsBackWorkflowAndOutboxRow() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String eventId = "evt-rollback-" + UUID.randomUUID();

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            Workflow wf = workflowRepository.save(Workflow.builder()
                    .name("rollback-wf")
                    .goal("test atomicity")
                    .status(WorkflowStatus.RUNNING)
                    .userId(1L)
                    .build());
            outboxWriter.enqueue(
                    eventId,
                    wf.getId(),
                    "WorkflowPausedEvent",
                    "workflow-paused",
                    WorkflowPausedEvent.builder()
                            .workflowId(wf.getId()).workflowName("rollback-wf")
                            .eventId(eventId).generation(1L).build()
            );
            throw new RuntimeException("Simulated failure before commit");
        })).hasMessageContaining("Simulated failure before commit");

        assertThat(outboxRepository.findByEventId(eventId)).isEmpty();
    }

    @Test
    void perWorkflowHeadOfLineOrderingBlocksSameWorkflowButAllowsOtherWorkflows() {
        // Workflow 100 has 2 events; Workflow 200 has 1 event
        outboxWriter.enqueue("wf100-e1", 100L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(100L).workflowName("w1").eventId("wf100-e1").generation(1L).build());
        outboxWriter.enqueue("wf100-e2", 100L, "WorkflowCancelledEvent", "workflow-cancelled",
                WorkflowCancelledEvent.builder().workflowId(100L).workflowName("w1").eventId("wf100-e2").generation(1L).build());
        outboxWriter.enqueue("wf200-e1", 200L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(200L).workflowName("w2").eventId("wf200-e1").generation(1L).build());

        Instant now = Instant.now().plusSeconds(1);
        List<OrchestratorOutboxEvent> batch1 = outboxStore.claimNextBatch("relay-A", 10, 60, now);

        // Must claim wf100-e1 and wf200-e1 ONLY (wf100-e2 blocked behind wf100-e1)
        assertThat(batch1).extracting(OrchestratorOutboxEvent::getEventId)
                .containsExactly("wf100-e1", "wf200-e1");

        // Second relay must NOT claim wf100-e2 while wf100-e1 is CLAIMED
        List<OrchestratorOutboxEvent> batch2 = outboxStore.claimNextBatch("relay-B", 10, 60, now);
        assertThat(batch2).isEmpty();

        // Transition wf100-e1 to RETRY_WAIT -> wf100-e2 STILL blocked behind wf100-e1
        assertThat(outboxStore.markRetryWaitFenced(batch1.get(0).getId(), "relay-A", 1,
                now.plusSeconds(30), "broker timeout", now)).isTrue();
        assertThat(outboxStore.claimNextBatch("relay-B", 10, 60, now)).isEmpty();

        // Transition wf100-e1 to DEAD_LETTERED -> wf100-e2 is now UNBLOCKED
        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED' WHERE id = ?",
                batch1.get(0).getId());
        List<OrchestratorOutboxEvent> batch3 = outboxStore.claimNextBatch("relay-B", 10, 60, now);
        assertThat(batch3).extracting(OrchestratorOutboxEvent::getEventId)
                .containsExactly("wf100-e2");
    }

    @Test
    void concurrentRelaysClaimDisjointRowsWithSkipLocked() throws Exception {
        for (long wfId = 1; wfId <= 12; wfId++) {
            outboxWriter.enqueue("conc-wf-" + wfId, wfId, "WorkflowPausedEvent", "workflow-paused",
                    WorkflowPausedEvent.builder().workflowId(wfId).workflowName("w").eventId("conc-wf-" + wfId).generation(1L).build());
        }

        Instant now = Instant.now().plusSeconds(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        try {
            Callable<List<OrchestratorOutboxEvent>> claimA = () -> {
                startLatch.await(5, TimeUnit.SECONDS);
                return outboxStore.claimNextBatch("relay-A", 6, 60, now);
            };
            Callable<List<OrchestratorOutboxEvent>> claimB = () -> {
                startLatch.await(5, TimeUnit.SECONDS);
                return outboxStore.claimNextBatch("relay-B", 6, 60, now);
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
        outboxWriter.enqueue("lease-evt-1", 500L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(500L).workflowName("w").eventId("lease-evt-1").generation(1L).build());

        Instant t0 = Instant.now().plusSeconds(1);
        List<OrchestratorOutboxEvent> claimedA = outboxStore.claimNextBatch("relay-A", 10, 10, t0);
        assertThat(claimedA).hasSize(1);
        long rowId = claimedA.get(0).getId();

        // Simulate lease expiration at t0 + 20s -> relay-B reclaims
        Instant t1 = t0.plusSeconds(20);
        List<OrchestratorOutboxEvent> reclaimedB = outboxStore.claimNextBatch("relay-B", 10, 60, t1);
        assertThat(reclaimedB).hasSize(1);
        assertThat(reclaimedB.get(0).getLockedBy()).isEqualTo("relay-B");

        // Stale relay-A attempts fenced finalize -> MUST fail (0 rows updated)
        assertThat(outboxStore.markPublishedFenced(rowId, "relay-A", t1)).isFalse();
        // Owner relay-B finalizes -> MUST succeed
        assertThat(outboxStore.markPublishedFenced(rowId, "relay-B", t1)).isTrue();
    }

    @Test
    void multiReplayAuditSurvivesPublishedRetentionCleanupAndNeverDeletesActiveRows() {
        OrchestratorOutboxEvent dlEvent = outboxWriter.enqueue("dl-evt-1", 600L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(600L).workflowName("w").eventId("dl-evt-1").generation(1L).build());
        outboxWriter.enqueue("active-pending", 601L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(601L).workflowName("w").eventId("active-pending").generation(1L).build());

        // Move dl-evt-1 to DEAD_LETTERED
        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED', attempt_count = 3 WHERE id = ?", dlEvent.getId());

        // First replay
        OrchestratorOutboxReplayAudit audit1 = replayService.replayDeadLetteredEvent("dl-evt-1", "alice", "Kafka recovered #1");
        assertThat(audit1.getReplaySequence()).isEqualTo(1);
        assertThat(audit1.getPreviousStatus()).isEqualTo(OutboxEventStatus.DEAD_LETTERED);
        assertThat(audit1.getResultingStatus()).isEqualTo(OutboxEventStatus.PENDING);

        // Fail again to DEAD_LETTERED and replay a second time
        jdbcTemplate.update("UPDATE orchestrator_outbox_events SET status = 'DEAD_LETTERED', attempt_count = 3 WHERE id = ?", dlEvent.getId());
        OrchestratorOutboxReplayAudit audit2 = replayService.replayDeadLetteredEvent("dl-evt-1", "bob", "Kafka recovered #2");
        assertThat(audit2.getReplaySequence()).isEqualTo(2);

        List<OrchestratorOutboxReplayAudit> history = replayService.getReplayHistory("dl-evt-1");
        assertThat(history).hasSize(2);
        assertThat(history).extracting(OrchestratorOutboxReplayAudit::getInitiatedBy).containsExactly("alice", "bob");

        // Mark dl-evt-1 PUBLISHED 10 days ago and run retention cleanup (7d)
        Instant oldPublished = Instant.now().minus(10, ChronoUnit.DAYS);
        jdbcTemplate.update(
                "UPDATE orchestrator_outbox_events SET status = 'PUBLISHED', published_at = ? WHERE id = ?",
                java.sql.Timestamp.from(oldPublished), dlEvent.getId()
        );

        OutboxCleanupScheduler cleanup = new OutboxCleanupScheduler(outboxStore, outboxProperties, Clock.systemUTC());
        int purged = cleanup.purgeExpiredPublishedEvents();
        assertThat(purged).isEqualTo(1);

        // Outbox row purged, active PENDING row untouched, audit trail preserved with outbox_event_id = NULL
        assertThat(outboxRepository.findByEventId("dl-evt-1")).isEmpty();
        assertThat(outboxRepository.findByEventId("active-pending")).isPresent();
        List<OrchestratorOutboxReplayAudit> survivedHistory = replayService.getReplayHistory("dl-evt-1");
        assertThat(survivedHistory).hasSize(2);
        assertThat(survivedHistory).allSatisfy(a -> assertThat(a.getOutboxEventId()).isNull());
    }

    @Test
    @SuppressWarnings("unchecked")
    void kafkaOutageRetriesAndAutoRecoversAndDrainModeRollbackDrainsPendingRows() {
        outboxWriter.enqueue("outage-evt-1", 700L, "WorkflowPausedEvent", "workflow-paused",
                WorkflowPausedEvent.builder().workflowId(700L).workflowName("w").eventId("outage-evt-1").generation(1L).build());

        AtomicBoolean brokerUp = new AtomicBoolean(false);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            if (!brokerUp.get()) {
                return CompletableFuture.failedFuture(new TimeoutException("Broker down"));
            }
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });

        // Tick 1: Broker down -> RETRY_WAIT
        OrchestratorOutboxRelay relayOutage = new OrchestratorOutboxRelay(
                outboxStore, kafkaTemplate, outboxProperties, objectMapper, null,
                Clock.fixed(Instant.now().plusSeconds(1), ZoneOffset.UTC), "relay-outage");
        assertThat(relayOutage.pollAndDispatch()).isZero();
        OrchestratorOutboxEvent afterOutage = outboxRepository.findByEventId("outage-evt-1").orElseThrow();
        assertThat(afterOutage.getStatus()).isEqualTo(OutboxEventStatus.RETRY_WAIT);
        assertThat(afterOutage.getAttemptCount()).isEqualTo(1);

        // Drain-mode rollback: writeEnabled=false, relayEnabled=true, broker recovers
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
