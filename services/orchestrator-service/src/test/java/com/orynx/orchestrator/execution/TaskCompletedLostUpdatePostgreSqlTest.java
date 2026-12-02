package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Deterministic PostgreSQL 17 concurrency regression test for the cross-topic lost-update race
 * in {@link ExecutionEventConsumer#consumeTaskCompleted}.
 *
 * <p>Forces the exact interleaving exposed by Step 64 E2E test 3a using {@link CountDownLatch}
 * barriers (no sleeps or timing luck):
 * <ol>
 *   <li>Thread 1 enters {@code consumeTaskCompleted}, loads {@code WorkflowExecution} while
 *       {@code status = RUNNING}, and pauses right before watermark persistence/commit.</li>
 *   <li>Thread 2 concurrently commits {@code PAUSED} (via {@code consumeWorkflowExecutionPaused})
 *       or {@code COMPLETED} (via {@code consumeWorkflowCompleted}).</li>
 *   <li>Thread 1 resumes and commits.</li>
 * </ol>
 *
 * <p>Against the buggy full-entity save / Hibernate dirty-check behavior, Thread 1 overwrote
 * {@code PAUSED} / {@code COMPLETED} back to {@code RUNNING}. With the detached-entity + atomic
 * column-targeted SQL update fix, {@code PAUSED} / {@code COMPLETED} (and terminal timestamps)
 * are preserved while {@code lastCompletedExecutionOrder} still advances legitimately.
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
@Testcontainers(disabledWithoutDocker = true)
class TaskCompletedLostUpdatePostgreSqlTest {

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
            .withDatabaseName("orynx_orch_lost_update_test")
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
    private WorkflowService workflowService;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired
    private WorkflowEventRecorder realWorkflowEventRecorder;

    @Autowired
    private HumanWaitRepository humanWaitRepository;

    @MockBean
    private KafkaProducer kafkaProducer;

    private WorkflowEventRecorder installTaskCompletedBarrier(
            Long executionId,
            CountDownLatch executionLoadedAsRunning,
            CountDownLatch allowTaskCompletedProceed
    ) {
        AtomicBoolean barrierArmed = new AtomicBoolean(true);
        WorkflowEventRecorder barrierRecorder = mock(WorkflowEventRecorder.class);
        doAnswer(invocation -> {
            WorkflowEventRecorder.RecordRequest rec = invocation.getArgument(0);
            realWorkflowEventRecorder.record(rec);
            if ("TASK_COMPLETED".equals(rec.getEventType())
                    && executionId.equals(rec.getExecutionId())
                    && barrierArmed.compareAndSet(true, false)) {
                executionLoadedAsRunning.countDown();
                if (!allowTaskCompletedProceed.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for allowTaskCompletedProceed");
                }
            }
            return null;
        }).when(barrierRecorder).record(any(WorkflowEventRecorder.RecordRequest.class));
        executionEventConsumer.setWorkflowEventRecorder(barrierRecorder);
        return barrierRecorder;
    }

    @Test
    void concurrentTaskCompletedCannotRevertPausedExecutionToRunning() throws Exception {
        long userId = 9641L;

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
                "prompt", "Approve deploy",
                "timeoutSeconds", 600
        ));

        CreateWorkflowTaskRequest deploy = new CreateWorkflowTaskRequest();
        deploy.setTaskKey("deploy");
        deploy.setName("Deploy");
        deploy.setTaskType("ECHO");
        deploy.setDependsOn(List.of("approve_deploy"));
        deploy.setConfig(Map.of("ticket", "{{tasks.approve_deploy.output.ticket}}"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("LostUpdate Pause Race WF");
        req.setGoal("Verify concurrent task-completed does not overwrite PAUSED");
        req.setTasks(List.of(prep, waitTask, deploy));

        Workflow wf = workflowService.createWorkflow(req, userId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, userId);
        Long executionId = exec.getId();

        CountDownLatch executionLoadedAsRunning = new CountDownLatch(1);
        CountDownLatch allowTaskCompletedProceed = new CountDownLatch(1);

        TaskCompletedEvent prepCompleted = TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("prep")
                .taskName("Prep")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .build();

        WorkflowExecutionPausedEvent pausedEvent = WorkflowExecutionPausedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .lastCompletedExecutionOrder(null)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .humanWaits(List.of(WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                        .taskKey("approve_deploy")
                        .waitType("APPROVAL")
                        .prompt("Approve deploy")
                        .timeoutSeconds(600L)
                        .build()))
                .build();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        installTaskCompletedBarrier(executionId, executionLoadedAsRunning, allowTaskCompletedProceed);
        try {
            Future<?> taskCompletedFuture = pool.submit(() -> executionEventConsumer.consumeTaskCompleted(prepCompleted));

            assertThat(executionLoadedAsRunning.await(10, TimeUnit.SECONDS))
                    .as("consumeTaskCompleted should reach barrier after loading RUNNING execution")
                    .isTrue();

            try {
                // Concurrently commit PAUSED + PENDING wait on a separate transaction.
                executionEventConsumer.consumeWorkflowExecutionPaused(pausedEvent);
            } finally {
                allowTaskCompletedProceed.countDown();
            }

            taskCompletedFuture.get(10, TimeUnit.SECONDS);
        } finally {
            executionEventConsumer.setWorkflowEventRecorder(realWorkflowEventRecorder);
            pool.shutdownNow();
        }

        WorkflowExecution finalExec = workflowExecutionRepository.findById(executionId).orElseThrow();
        WorkflowExecutionTask finalPrep = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "prep").orElseThrow();
        List<HumanWait> pendingWaits = humanWaitRepository.findByExecutionIdAndStatus(
                executionId, HumanWaitStatus.PENDING);

        assertThat(finalExec.getStatus())
                .as("Concurrent consumeTaskCompleted must NOT overwrite PAUSED back to RUNNING")
                .isEqualTo(WorkflowStatus.PAUSED);
        assertThat(finalExec.getLastCompletedExecutionOrder())
                .as("Legitimate task-completed watermark bookkeeping must still be persisted")
                .isEqualTo(1);
        assertThat(finalPrep.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(pendingWaits).hasSize(1);
    }

    @Test
    void concurrentTaskCompletedCannotRevertCompletedExecutionToRunning() throws Exception {
        long userId = 9642L;

        CreateWorkflowTaskRequest step1 = new CreateWorkflowTaskRequest();
        step1.setTaskKey("step1");
        step1.setName("Step 1");
        step1.setTaskType("NOOP");

        CreateWorkflowTaskRequest step2 = new CreateWorkflowTaskRequest();
        step2.setTaskKey("step2");
        step2.setName("Step 2");
        step2.setTaskType("ECHO");
        step2.setDependsOn(List.of("step1"));
        step2.setConfig(Map.of("msg", "done"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("LostUpdate Complete Race WF");
        req.setGoal("Verify concurrent task-completed does not overwrite COMPLETED");
        req.setTasks(List.of(step1, step2));

        Workflow wf = workflowService.createWorkflow(req, userId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, userId);
        Long executionId = exec.getId();

        // Settle step1 cleanly first.
        executionEventConsumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("step1")
                .taskName("Step 1")
                .executionOrder(1)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .build());

        CountDownLatch executionLoadedAsRunning = new CountDownLatch(1);
        CountDownLatch allowTaskCompletedProceed = new CountDownLatch(1);

        TaskCompletedEvent step2Completed = TaskCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .taskKey("step2")
                .taskName("Step 2")
                .executionOrder(2)
                .success(true)
                .attempts(1)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .build();

        WorkflowCompletedEvent wfCompleted = WorkflowCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .success(true)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .build();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        installTaskCompletedBarrier(executionId, executionLoadedAsRunning, allowTaskCompletedProceed);
        try {
            Future<?> taskCompletedFuture = pool.submit(() -> executionEventConsumer.consumeTaskCompleted(step2Completed));

            assertThat(executionLoadedAsRunning.await(10, TimeUnit.SECONDS))
                    .as("consumeTaskCompleted should reach barrier after loading RUNNING execution")
                    .isTrue();

            try {
                // Concurrently commit COMPLETED (plus completedAt & durationMs) on a separate transaction.
                executionEventConsumer.consumeWorkflowCompleted(wfCompleted);
            } finally {
                allowTaskCompletedProceed.countDown();
            }

            taskCompletedFuture.get(10, TimeUnit.SECONDS);
        } finally {
            executionEventConsumer.setWorkflowEventRecorder(realWorkflowEventRecorder);
            pool.shutdownNow();
        }

        WorkflowExecution finalExec = workflowExecutionRepository.findById(executionId).orElseThrow();
        WorkflowExecutionTask finalStep2 = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "step2").orElseThrow();

        assertThat(finalExec.getStatus())
                .as("Concurrent consumeTaskCompleted must NOT overwrite COMPLETED back to RUNNING")
                .isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(finalExec.getCompletedAt())
                .as("Terminal completedAt timestamp must be preserved")
                .isNotNull();
        assertThat(finalExec.getDurationMs())
                .as("Terminal durationMs must be preserved")
                .isNotNull();
        assertThat(finalExec.getLastCompletedExecutionOrder())
                .as("Legitimate task-completed watermark bookkeeping must still advance to 2")
                .isEqualTo(2);
        assertThat(finalStep2.getStatus()).isEqualTo(TaskStatus.COMPLETED);
    }
}
