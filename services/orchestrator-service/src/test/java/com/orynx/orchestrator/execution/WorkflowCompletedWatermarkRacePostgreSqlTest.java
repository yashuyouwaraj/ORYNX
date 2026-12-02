package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic PostgreSQL 17 concurrency regression test for the reverse cross-topic
 * completion-watermark race in {@link ExecutionEventConsumer#consumeWorkflowCompleted}.
 *
 * <p>Forces the exact interleaving using {@link CountDownLatch} barriers (zero sleeps):
 * <ol>
 *   <li>Thread 1 enters {@code consumeWorkflowCompleted} and reads {@code WorkflowExecution}
 *       with an older watermark ({@code lastCompletedExecutionOrder = 1}).</li>
 *   <li>Thread 2 concurrently runs {@code consumeTaskCompleted} for task 2 and commits the
 *       higher watermark ({@code lastCompletedExecutionOrder = 2}).</li>
 *   <li>Thread 1 resumes and completes the execution.</li>
 * </ol>
 *
 * <p>Against the buggy full-entity {@code workflowExecutionRepository.save(execution)}, Thread 1
 * regressed {@code lastCompletedExecutionOrder} from 2 back to 1. With the detached-entity +
 * atomic column-targeted {@code completeExecution} update, the final execution is {@code COMPLETED}
 * with {@code completedAt}/{@code durationMs} preserved AND {@code lastCompletedExecutionOrder == 2}.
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
@Import(WorkflowCompletedWatermarkRacePostgreSqlTest.BarrierConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class WorkflowCompletedWatermarkRacePostgreSqlTest {

    private record ReadBarrier(
            Long targetExecutionId,
            String targetThreadName,
            CountDownLatch loadedOlderWatermark,
            CountDownLatch allowResume
    ) {}

    private static final AtomicReference<ReadBarrier> ACTIVE_BARRIER = new AtomicReference<>();

    @TestConfiguration
    static class BarrierConfig {
        @Bean
        static BeanPostProcessor executionRepoBarrierPostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof WorkflowExecutionRepository repo) {
                        return Proxy.newProxyInstance(
                                WorkflowExecutionRepository.class.getClassLoader(),
                                new Class<?>[]{WorkflowExecutionRepository.class},
                                (proxy, method, args) -> {
                                    Object result;
                                    try {
                                        result = method.invoke(repo, args);
                                    } catch (InvocationTargetException ex) {
                                        throw ex.getTargetException();
                                    }
                                    ReadBarrier barrier = ACTIVE_BARRIER.get();
                                    if (barrier != null
                                            && "findByIdAndWorkflowId".equals(method.getName())
                                            && args != null
                                            && args.length >= 1
                                            && barrier.targetExecutionId().equals(args[0])
                                            && barrier.targetThreadName().equals(Thread.currentThread().getName())
                                            && ACTIVE_BARRIER.compareAndSet(barrier, null)) {
                                        barrier.loadedOlderWatermark().countDown();
                                        if (!barrier.allowResume().await(10, TimeUnit.SECONDS)) {
                                            throw new IllegalStateException("Timed out waiting for allowResume barrier");
                                        }
                                    }
                                    return result;
                                }
                        );
                    }
                    return bean;
                }
            };
        }
    }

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

    @AfterEach
    void clearBarrier() {
        ACTIVE_BARRIER.set(null);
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
            .withDatabaseName("orynx_orch_watermark_race_test")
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

    @MockBean
    private KafkaProducer kafkaProducer;

    @Test
    void consumeWorkflowCompletedDoesNotRegressWatermarkAdvancedConcurrentlyByTaskCompleted() throws Exception {
        long userId = 9651L;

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
        req.setName("Completion Watermark Race WF");
        req.setGoal("Verify consumeWorkflowCompleted does not regress concurrent watermark advancement");
        req.setTasks(List.of(step1, step2));

        Workflow wf = workflowService.createWorkflow(req, userId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, userId);
        Long executionId = exec.getId();

        // Advance watermark to 1 cleanly before triggering the race on task 2.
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

        assertThat(workflowExecutionRepository.findById(executionId).orElseThrow().getLastCompletedExecutionOrder())
                .isEqualTo(1);

        CountDownLatch loadedOlderWatermark = new CountDownLatch(1);
        CountDownLatch allowWorkflowCompletedResume = new CountDownLatch(1);
        String wfCompletedThreadName = "wf-completed-race-thread";

        ACTIVE_BARRIER.set(new ReadBarrier(
                executionId,
                wfCompletedThreadName,
                loadedOlderWatermark,
                allowWorkflowCompletedResume
        ));

        WorkflowCompletedEvent wfCompleted = WorkflowCompletedEvent.builder()
                .workflowId(wf.getId())
                .executionId(executionId)
                .workflowName(wf.getName())
                .success(true)
                .generation(exec.getExecutionGeneration())
                .eventId(UUID.randomUUID().toString())
                .build();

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

        ExecutorService pool = Executors.newSingleThreadExecutor(r -> new Thread(r, wfCompletedThreadName));
        try {
            // 1. Thread 1 enters consumeWorkflowCompleted and reads execution with watermark=1,
            //    then pauses at the barrier before persisting completion.
            Future<?> wfCompletedFuture = pool.submit(() -> executionEventConsumer.consumeWorkflowCompleted(wfCompleted));

            assertThat(loadedOlderWatermark.await(10, TimeUnit.SECONDS))
                    .as("consumeWorkflowCompleted should read older watermark (1) and hit barrier")
                    .isTrue();

            try {
                // 2. Thread 2 (test thread) concurrently commits task-completed for step2,
                //    advancing last_completed_execution_order from 1 to 2 in PostgreSQL.
                executionEventConsumer.consumeTaskCompleted(step2Completed);
                assertThat(workflowExecutionRepository.findById(executionId).orElseThrow().getLastCompletedExecutionOrder())
                        .as("consumeTaskCompleted should commit watermark=2 before consumeWorkflowCompleted resumes")
                        .isEqualTo(2);
            } finally {
                // 3. Resume consumeWorkflowCompleted so it completes the execution.
                allowWorkflowCompletedResume.countDown();
            }

            wfCompletedFuture.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        WorkflowExecution finalExec = workflowExecutionRepository.findById(executionId).orElseThrow();
        WorkflowExecutionTask finalStep2 = workflowExecutionTaskRepository
                .findByExecutionIdAndTaskKey(executionId, "step2").orElseThrow();

        assertThat(finalExec.getStatus())
                .as("Execution must reach COMPLETED")
                .isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(finalExec.getCompletedAt())
                .as("Completion timestamp must be persisted")
                .isNotNull();
        assertThat(finalExec.getDurationMs())
                .as("Completion durationMs must be persisted")
                .isNotNull();
        assertThat(finalExec.getLastCompletedExecutionOrder())
                .as("consumeWorkflowCompleted must NOT regress lastCompletedExecutionOrder from 2 back to 1")
                .isEqualTo(2);
        assertThat(finalStep2.getStatus()).isEqualTo(TaskStatus.COMPLETED);
    }
}
