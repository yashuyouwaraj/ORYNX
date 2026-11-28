package com.orynx.execution.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.config.ExecutionConsumerRebalanceListener;
import com.orynx.execution.config.ExecutionInstanceIdentity;
import com.orynx.execution.config.ExecutionKafkaTopicProperties;
import com.orynx.execution.config.ExecutionKafkaTopologyConfig;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.ExecutionCoordinationStatus;
import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.coordination.WorkflowExecutionCoordinationRepository;
import com.orynx.execution.dag.DagExecutionCoordinator;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.ExecutionService;
import com.orynx.execution.execution.TaskExecutor;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowExecutionDispatcher;
import com.orynx.execution.execution.WorkflowExecutionEngine;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.kafka.ExecutionRequestConsumer;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.recovery.ExecutionRecoveryScanner;
import com.orynx.execution.worker.ExecutionWorkerProperties;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 35: Real EmbeddedKafka (6 partitions) + Real PostgreSQL 17 Testcontainers
 * multi-instance execution plane validation harness.
 *
 * <p>Runs TWO independent execution instances (exec-instance-A and exec-instance-B)
 * in the same Kafka consumer group sharing real PostgreSQL coordination, checkpoints,
 * and transactional outbox tables.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_execution",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.jpa.hibernate.ddl-auto=validate",
        "orynx.execution.outbox.relay-enabled=false",
        "orynx.execution.outbox.cleanup.enabled=false",
        "orynx.execution.worker.recovery-enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.execution.kafka.topics.provisioning-enabled=true",
        "orynx.execution.kafka.topics.execution-partitions=6",
        "orynx.execution.kafka.topics.control-partitions=6",
        "orynx.execution.kafka.topics.dlt-partitions=3",
        "orynx.execution.kafka.topics.replication-factor=1",
        "orynx.execution.kafka.consumer.concurrency=2",
        "jwt.secret=step35-multi-instance-test-secret-at-least-32-bytes!!"
})
@EmbeddedKafka(
        partitions = 6,
        topics = {
                "workflow-execution",
                "workflow-execution.DLT",
                "workflow-cancelled",
                "workflow-paused",
                "workflow-resumed",
                "task-started",
                "task-completed",
                "workflow-completed",
                "workflow-execution-paused"
        }
)
@Testcontainers(disabledWithoutDocker = true)
class Step35MultiInstanceExecutionKafkaPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step35_multi_exec")
            .withUsername("orynx")
            .withPassword("orynx");

    @BeforeAll
    static void preMigrateOrchestrator() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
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
    static void restoreTz() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        registry.add("spring.kafka.bootstrap-servers", () -> System.getProperty("spring.embedded.kafka.brokers"));
    }

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Autowired
    private KafkaAdmin kafkaAdmin;

    @Autowired
    private ExecutionKafkaTopicProperties topicProperties;

    @Autowired
    private ExecutionCoordinationService coordinationService;

    @Autowired
    private WorkflowExecutionCoordinationRepository coordinationRepository;

    @Autowired
    private TaskCheckpointService checkpointService;

    @Autowired
    private WorkflowTaskCheckpointRepository checkpointRepository;

    @Autowired
    private ExecutionOutboxRepository outboxRepository;

    @Autowired
    private ExecutionOutboxStore outboxStore;

    @Autowired
    private ConcurrentKafkaListenerContainerFactory<?, ?> productionContainerFactory;

    @Autowired
    private KafkaListenerEndpointRegistry listenerEndpointRegistry;

    @Autowired
    private ExecutionConsumerRebalanceListener productionRebalanceListener;

    @Autowired
    private WorkflowExecutionEngine workflowExecutionEngine;

    @Autowired
    private ExecutionEventProducer eventProducer;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("DELETE FROM execution_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM execution_outbox_events");
        jdbcTemplate.execute("DELETE FROM workflow_task_checkpoints");
        jdbcTemplate.execute("DELETE FROM workflow_execution_coordination");
    }

    @Test
    void multiInstance_partitionDistribution_distributedExecution_duplicateSafety_rebalance_and_recovery() throws Exception {
        // AUD35-001: Verify production BeanPostProcessor wired ExecutionConsumerRebalanceListener onto
        // Spring Boot's ConcurrentKafkaListenerContainerFactory AND real @KafkaListener containers!
        assertThat(productionContainerFactory.getContainerProperties().getConsumerRebalanceListener())
                .isSameAs(productionRebalanceListener);
        assertThat(listenerEndpointRegistry.getListenerContainers()).isNotEmpty();
        for (MessageListenerContainer mlc : listenerEndpointRegistry.getListenerContainers()) {
            assertThat(mlc.getContainerProperties().getConsumerRebalanceListener())
                    .as("Production @KafkaListener container %s must have ExecutionConsumerRebalanceListener", mlc.getListenerId())
                    .isSameAs(productionRebalanceListener);
            // Stop default single-context listener so only the two explicit test instances (instA & instB) compete
            mlc.stop();
        }

        // Verify declarative topology verifier checks all 8 core topics against EmbeddedKafka (AUD35-003)
        SimpleMeterRegistry verifierRegistry = new SimpleMeterRegistry();
        ExecutionMetrics verifierMetrics = new ExecutionMetrics(verifierRegistry);
        ExecutionKafkaTopologyConfig.verifyTopology(kafkaAdmin, topicProperties, verifierMetrics);

        String groupId = "exec-group-step35-" + System.currentTimeMillis();
        ExecutionInstanceRuntime instA = createInstance("exec-instance-A", groupId);
        ExecutionInstanceRuntime instB = createInstance("exec-instance-B", groupId);

        try {
            instA.container.start();
            instB.container.start();

            // A. Both instances join the same group and share all 6 partitions without overlap
            awaitCondition(15_000, () -> {
                Set<Integer> aParts = instA.rebalanceListener.getAssignedPartitions("workflow-execution");
                Set<Integer> bParts = instB.rebalanceListener.getAssignedPartitions("workflow-execution");
                return !aParts.isEmpty() && !bParts.isEmpty() && (aParts.size() + bParts.size() == 6);
            });

            Set<Integer> aParts = instA.rebalanceListener.getAssignedPartitions("workflow-execution");
            Set<Integer> bParts = instB.rebalanceListener.getAssignedPartitions("workflow-execution");
            Set<Integer> union = new HashSet<>(aParts);
            union.addAll(bParts);
            assertThat(union).containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5);
            assertThat(aParts).doesNotContainAnyElementsOf(bParts);

            // B. Publish 8 independent workflows keyed by workflowId -> distributed across both A and B
            for (long wfId = 9001L; wfId <= 9008L; wfId++) {
                WorkflowExecutionRequestEvent req = buildNoopWorkflow(wfId, "wf-" + wfId, 1L);
                kafkaTemplate.send("workflow-execution", String.valueOf(wfId), req).get(5, TimeUnit.SECONDS);
            }

            awaitCondition(20_000, () -> {
                long completed = coordinationRepository.findAll().stream()
                        .filter(c -> c.getWorkflowId() >= 9001L && c.getWorkflowId() <= 9008L)
                        .filter(c -> c.getStatus() == ExecutionCoordinationStatus.COMPLETED)
                        .count();
                return completed == 8;
            });

            List<WorkflowExecutionCoordination> rows = coordinationRepository.findAll().stream()
                    .filter(c -> c.getWorkflowId() >= 9001L && c.getWorkflowId() <= 9008L)
                    .toList();
            Set<String> owners = rows.stream().map(WorkflowExecutionCoordination::getInstanceId).collect(Collectors.toSet());
            assertThat(owners).containsExactlyInAnyOrder("exec-instance-A", "exec-instance-B");

            // Verify every workflow has monotonic aggregate_sequence outbox events and exactly 1 WorkflowCompletedEvent
            for (long wfId = 9001L; wfId <= 9008L; wfId++) {
                List<ExecutionOutboxEvent> wfEvents = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc(String.valueOf(wfId));
                assertThat(wfEvents).isNotEmpty();
                long completedEvents = wfEvents.stream().filter(e -> "WorkflowCompletedEvent".equals(e.getEventType())).count();
                assertThat(completedEvents).isEqualTo(1);
                for (int i = 0; i < wfEvents.size(); i++) {
                    assertThat(wfEvents.get(i).getAggregateSequence()).isEqualTo(i + 1L);
                }
            }

            // C. Duplicate delivery of already-completed workflow 9001 is rejected cleanly with zero duplicate outbox events
            int outboxCountBefore = outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("9001").size();
            kafkaTemplate.send("workflow-execution", "9001", buildNoopWorkflow(9001L, "wf-9001", 1L))
                    .get(5, TimeUnit.SECONDS);
            Thread.sleep(500);
            assertThat(outboxRepository.findByAggregateIdOrderByAggregateSequenceAsc("9001")).hasSize(outboxCountBefore);

            // D. Instance A failure -> Kafka rebalance assigns all 6 partitions to Instance B
            instA.container.stop();
            awaitCondition(15_000, () ->
                    instB.rebalanceListener.getAssignedPartitions("workflow-execution").size() == 6);
            assertThat(instB.rebalanceListener.getAssignedPartitions("workflow-execution"))
                    .containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5);

            // E. Abandoned workflow owned by crashed Instance A (expired lease, task-1 checkpointed)
            //    is reclaimed by Instance B, skips task-1, completes task-2, and fences stale Instance A!
            long abandonedWfId = 9500L;
            WorkflowExecutionRequestEvent twoTaskWf = WorkflowExecutionRequestEvent.builder()
                    .workflowId(abandonedWfId)
                    .workflowName("wf-abandoned-9500")
                    .generation(1L)
                    .eventId("evt-9500")
                    .executionMode("NORMAL")
                    .tasks(List.of(
                            TaskExecutionRequest.builder().taskKey("t1").name("Task 1").taskType("NOOP").executionOrder(1).maxRetries(0).build(),
                            TaskExecutionRequest.builder().taskKey("t2").name("Task 2").taskType("NOOP").executionOrder(2).maxRetries(0).dependsOn(List.of("t1")).build()
                    ))
                    .build();
            String payloadJson = objectMapper.writeValueAsString(twoTaskWf);
            Instant past = Instant.now().minusSeconds(600);
            coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                    .workflowId(abandonedWfId)
                    .workflowName("wf-abandoned-9500")
                    .status(ExecutionCoordinationStatus.RUNNING)
                    .instanceId("exec-instance-A")
                    .acquiredAt(past)
                    .updatedAt(past)
                    .leaseExpiresAt(past.plusSeconds(60))
                    .generation(1L)
                    .recoveryAttempts(0)
                    .payloadJson(payloadJson)
                    .build());
            // Task 1 already checkpointed COMPLETED by Instance A before crash
            checkpointService.markTaskTerminal(abandonedWfId, "t1", "Task 1", "NOOP", 1, null,
                    TaskCheckpointStatus.COMPLETED, 1L, "exec-instance-A", 1, "{\"done\":true}", null, null);

            // Instance B recovers abandoned workflow
            WorkflowExecutionCoordination abandonedRow = coordinationRepository.findById(abandonedWfId).orElseThrow();
            instB.recoveryScanner.recoverExecution(abandonedRow);

            awaitCondition(10_000, () ->
                    coordinationRepository.findById(abandonedWfId)
                            .map(c -> c.getStatus() == ExecutionCoordinationStatus.COMPLETED)
                            .orElse(false));

            WorkflowExecutionCoordination recovered = coordinationRepository.findById(abandonedWfId).orElseThrow();
            assertThat(recovered.getInstanceId()).isEqualTo("exec-instance-B");
            assertThat(recovered.getGeneration()).isEqualTo(2L);
            assertThat(checkpointRepository.findByWorkflowIdAndTaskKey(abandonedWfId, "t2"))
                    .isPresent()
                    .get()
                    .extracting(c -> c.getStatus())
                    .isEqualTo(TaskCheckpointStatus.COMPLETED);

            // Stale Instance A at generation 1 is strictly fenced on heartbeat & completion
            assertThat(coordinationService.heartbeat(abandonedWfId, 1L, "exec-instance-A", 300L)).isFalse();
            assertThatThrownBy(() -> coordinationService.markCompleted(abandonedWfId, 1L, "exec-instance-A", true))
                    .isInstanceOf(StaleWorkerExecutionException.class);

            // F. Concurrent recovery race between Instance A and Instance B on an expired workflow -> exactly 1 RECLAIMED
            long raceWfId = 9600L;
            coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                    .workflowId(raceWfId)
                    .workflowName("wf-race-9600")
                    .status(ExecutionCoordinationStatus.RUNNING)
                    .instanceId("dead-node")
                    .acquiredAt(past)
                    .updatedAt(past)
                    .leaseExpiresAt(past.plusSeconds(60))
                    .generation(1L)
                    .recoveryAttempts(0)
                    .payloadJson(objectMapper.writeValueAsString(buildNoopWorkflow(raceWfId, "wf-race-9600", 1L)))
                    .build());

            ExecutorService racePool = Executors.newFixedThreadPool(2);
            CountDownLatch gate = new CountDownLatch(1);
            Callable<ExecutionCoordinationService.RecoveryOutcome> claimA = () -> {
                gate.await(5, TimeUnit.SECONDS);
                return coordinationService.reclaimForRecovery(raceWfId, "exec-instance-A", 300L, 3).outcome();
            };
            Callable<ExecutionCoordinationService.RecoveryOutcome> claimB = () -> {
                gate.await(5, TimeUnit.SECONDS);
                return coordinationService.reclaimForRecovery(raceWfId, "exec-instance-B", 300L, 3).outcome();
            };
            Future<ExecutionCoordinationService.RecoveryOutcome> fa = racePool.submit(claimA);
            Future<ExecutionCoordinationService.RecoveryOutcome> fb = racePool.submit(claimB);
            gate.countDown();
            List<ExecutionCoordinationService.RecoveryOutcome> outcomes = List.of(
                    fa.get(10, TimeUnit.SECONDS),
                    fb.get(10, TimeUnit.SECONDS)
            );
            racePool.shutdownNow();
            assertThat(outcomes).containsExactlyInAnyOrder(
                    ExecutionCoordinationService.RecoveryOutcome.RECLAIMED,
                    ExecutionCoordinationService.RecoveryOutcome.INELIGIBLE
            );

            // G. AUD35-004: Multi-instance concurrent ExecutionOutboxRelay competition on PostgreSQL SKIP LOCKED
            //    publishing to real EmbeddedKafka with distinct instance relay IDs
            ExecutionOutboxProperties relayProps = new ExecutionOutboxProperties();
            relayProps.setRelayEnabled(true);
            ExecutionOutboxRelay relayA = new ExecutionOutboxRelay(
                    outboxStore, kafkaTemplate, relayProps, objectMapper, null,
                    java.time.Clock.systemUTC(), "relay:exec-instance-A");
            ExecutionOutboxRelay relayB = new ExecutionOutboxRelay(
                    outboxStore, kafkaTemplate, relayProps, objectMapper, null,
                    java.time.Clock.systemUTC(), "relay:exec-instance-B");

            ExecutorService relayPool = Executors.newFixedThreadPool(2);
            CountDownLatch relayGate = new CountDownLatch(1);
            Callable<Integer> drainA = () -> {
                relayGate.await(5, TimeUnit.SECONDS);
                int total = 0;
                for (int i = 0; i < 10; i++) {
                    total += relayA.pollAndDispatch();
                }
                return total;
            };
            Callable<Integer> drainB = () -> {
                relayGate.await(5, TimeUnit.SECONDS);
                int total = 0;
                for (int i = 0; i < 10; i++) {
                    total += relayB.pollAndDispatch();
                }
                return total;
            };
            Future<Integer> ra = relayPool.submit(drainA);
            Future<Integer> rb = relayPool.submit(drainB);
            relayGate.countDown();
            int publishedByBoth = ra.get(15, TimeUnit.SECONDS) + rb.get(15, TimeUnit.SECONDS);
            relayPool.shutdownNow();

            long totalOutboxRows = outboxRepository.count();
            long publishedOutboxRows = outboxRepository.countByStatus(ExecutionOutboxStatus.PUBLISHED);
            assertThat(publishedByBoth).isGreaterThan(0);
            assertThat(publishedOutboxRows).isEqualTo(totalOutboxRows);
        } finally {
            instA.shutdown();
            instB.shutdown();
        }
    }

    private WorkflowExecutionRequestEvent buildNoopWorkflow(long wfId, String name, long gen) {
        return WorkflowExecutionRequestEvent.builder()
                .workflowId(wfId)
                .workflowName(name)
                .generation(gen)
                .eventId("evt-" + wfId + "-g" + gen)
                .executionMode("NORMAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder()
                                .taskKey("task-1")
                                .name("Noop Task")
                                .taskType("NOOP")
                                .executionOrder(1)
                                .maxRetries(0)
                                .build()
                ))
                .build();
    }

    private ExecutionInstanceRuntime createInstance(String instanceId, String groupId) {
        ExecutionInstanceIdentity identity = new ExecutionInstanceIdentity(instanceId);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(meterRegistry);
        ExecutionConsumerRebalanceListener rebalanceListener = new ExecutionConsumerRebalanceListener(identity, metrics);

        ExecutionWorkerProperties workerProps = new ExecutionWorkerProperties();
        workerProps.setCorePoolSize(2);
        workerProps.setMaxPoolSize(4);
        workerProps.setQueueCapacity(20);
        workerProps.setLeaseDurationSeconds(300L);

        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(4);
        pool.setQueueCapacity(20);
        pool.setThreadNamePrefix(instanceId + "-worker-");
        pool.initialize();

        WorkflowPauseRegistry pauseReg = new WorkflowPauseRegistry();
        ActiveExecutionTracker tracker = new ActiveExecutionTracker();
        WorkflowExecutionDispatcher dispatcher = new WorkflowExecutionDispatcher(
                pool, workflowExecutionEngine, coordinationService, tracker, workerProps, identity);
        ExecutionService execService = new ExecutionService(dispatcher);
        ExecutionRequestConsumer consumer = new ExecutionRequestConsumer(
                execService, coordinationService, dispatcher, workerProps, objectMapper, pauseReg, tracker);
        ExecutionRecoveryScanner recoveryScanner = new ExecutionRecoveryScanner(
                coordinationService, dispatcher, eventProducer, workerProps, objectMapper);

        Map<String, Object> consumerProps = new HashMap<>();
        consumerProps.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
        consumerProps.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        consumerProps.put(ConsumerConfig.CLIENT_ID_CONFIG, instanceId);
        consumerProps.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerProps.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        consumerProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, JsonDeserializer.class);
        consumerProps.put(JsonDeserializer.TRUSTED_PACKAGES, "*");
        consumerProps.put(JsonDeserializer.VALUE_DEFAULT_TYPE, WorkflowExecutionRequestEvent.class.getName());

        DefaultKafkaConsumerFactory<String, WorkflowExecutionRequestEvent> cf =
                new DefaultKafkaConsumerFactory<>(consumerProps);
        ContainerProperties containerProps = new ContainerProperties("workflow-execution");
        containerProps.setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        containerProps.setConsumerRebalanceListener(rebalanceListener);
        containerProps.setMessageListener((AcknowledgingMessageListener<String, WorkflowExecutionRequestEvent>)
                (ConsumerRecord<String, WorkflowExecutionRequestEvent> record, Acknowledgment ack) ->
                        consumer.consume(record.value(), ack));

        ConcurrentMessageListenerContainer<String, WorkflowExecutionRequestEvent> container =
                new ConcurrentMessageListenerContainer<>(cf, containerProps);
        container.setConcurrency(2);
        container.setBeanName(instanceId + "-container");

        return new ExecutionInstanceRuntime(container, pool, dispatcher, rebalanceListener, recoveryScanner);
    }

    private void awaitCondition(long timeoutMs, Callable<Boolean> condition) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.call())) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(condition.call()).as("Condition did not become true within %dms", timeoutMs).isTrue();
    }

    private record ExecutionInstanceRuntime(
            ConcurrentMessageListenerContainer<String, WorkflowExecutionRequestEvent> container,
            ThreadPoolTaskExecutor pool,
            WorkflowExecutionDispatcher dispatcher,
            ExecutionConsumerRebalanceListener rebalanceListener,
            ExecutionRecoveryScanner recoveryScanner
    ) {
        void shutdown() {
            try {
                container.stop();
            } catch (Exception ignored) {}
            try {
                dispatcher.shutdownHeartbeat();
            } catch (Exception ignored) {}
            try {
                pool.shutdown();
            } catch (Exception ignored) {}
        }
    }
}
