package com.orynx.orchestrator.hitl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 63/64: Deterministic PostgreSQL 17 regression test for HUMAN_WAIT pause-atomicity.
 *
 * <p>Verifies that:
 * <ol>
 *   <li>A PENDING human wait created via {@link ExecutionEventConsumer#consumeWorkflowExecutionPaused}
 *       cannot become visible to a concurrent reader on a separate transaction before the owning
 *       {@code WorkflowExecution.status = PAUSED} update commits (would fail deterministically
 *       against the pre-Step-63 {@code REQUIRES_NEW} implementation).</li>
 *   <li>Once the pause transaction commits, both {@code PAUSED} and the {@code PENDING} wait are
 *       atomically visible, and immediate approval succeeds with {@code APPROVED} / {@code DISPATCHED}.</li>
 *   <li>Duplicate Kafka delivery of {@link WorkflowExecutionPausedEvent} is idempotent via PostgreSQL
 *       {@code ON CONFLICT DO NOTHING} without aborting or rolling back the consumer transaction.</li>
 * </ol>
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
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step63HumanWaitPauseAtomicityPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step63_atomicity_test")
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
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private HumanWaitRepository humanWaitRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("owner" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private record RunningExecutionFixture(Workflow workflow, WorkflowExecutionResponse execution) {}

    private RunningExecutionFixture createRunningHitlExecution(long userId, String suffix) {
        CreateWorkflowTaskRequest waitTask = new CreateWorkflowTaskRequest();
        waitTask.setTaskKey("approve_release");
        waitTask.setName("Approve Release");
        waitTask.setTaskType("HUMAN_WAIT");
        waitTask.setConfig(Map.of(
                "waitType", "APPROVAL",
                "prompt", "Approve atomic pause test " + suffix,
                "timeoutSeconds", 600
        ));

        CreateWorkflowTaskRequest downstream = new CreateWorkflowTaskRequest();
        downstream.setTaskKey("deploy");
        downstream.setName("Deploy");
        downstream.setTaskType("ECHO");
        downstream.setDependsOn(List.of("approve_release"));
        downstream.setConfig(Map.of("ticket", "{{tasks.approve_release.output.ticket}}"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step63 Atomicity WF " + suffix);
        req.setGoal("Verify atomic PAUSED + PENDING human wait visibility");
        req.setTasks(List.of(waitTask, downstream));

        Workflow wf = workflowService.createWorkflow(req, userId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, userId);
        return new RunningExecutionFixture(wf, exec);
    }

    private WorkflowExecutionPausedEvent pausedEventFor(RunningExecutionFixture fixture, String eventId) {
        WorkflowExecutionPausedEvent.HumanWaitSpec waitSpec = WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                .taskKey("approve_release")
                .waitType("APPROVAL")
                .prompt("Approve atomic pause test")
                .timeoutSeconds(600L)
                .build();

        return WorkflowExecutionPausedEvent.builder()
                .workflowId(fixture.workflow().getId())
                .executionId(fixture.execution().getId())
                .workflowName(fixture.workflow().getName())
                .lastCompletedExecutionOrder(0)
                .generation(fixture.execution().getExecutionGeneration())
                .eventId(eventId)
                .humanWaits(List.of(waitSpec))
                .build();
    }

    @Test
    void pendingHumanWaitIsNotVisibleBeforeExecutionPausedCommits() throws Exception {
        long userId = 9631L;
        String userJwt = mintJwt(userId);
        RunningExecutionFixture fixture = createRunningHitlExecution(userId, "visibility");
        Long executionId = fixture.execution().getId();

        WorkflowExecutionPausedEvent pausedEvent = pausedEventFor(fixture, UUID.randomUUID().toString());

        CountDownLatch insideUncommittedTx = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);

        TransactionTemplate outerTx = new TransactionTemplate(transactionManager);
        outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate readerTx = new TransactionTemplate(transactionManager);
        readerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        readerTx.setReadOnly(true);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Thread 1: executes consumeWorkflowExecutionPaused inside an uncommitted transaction
            // and pauses at a deterministic barrier right before commit.
            Future<?> consumerFuture = pool.submit(() -> outerTx.executeWithoutResult(status -> {
                executionEventConsumer.consumeWorkflowExecutionPaused(pausedEvent);
                insideUncommittedTx.countDown();
                try {
                    if (!allowCommit.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for allowCommit barrier");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted at commit barrier", ex);
                }
            }));

            assertThat(insideUncommittedTx.await(10, TimeUnit.SECONDS))
                    .as("Consumer transaction should reach pre-commit barrier")
                    .isTrue();

            try {
                // Separate read-only transaction (PostgreSQL READ COMMITTED):
                // While the consumer transaction is uncommitted, execution is still RUNNING and
                // the PENDING human_waits row MUST NOT be visible yet.
                // Against the pre-Step-63 REQUIRES_NEW implementation, the PENDING wait was already
                // committed and visible here, causing this assertion to fail deterministically.
                readerTx.executeWithoutResult(status -> {
                    WorkflowExecution observedExec = workflowExecutionRepository.findById(executionId).orElseThrow();
                    List<HumanWait> observedWaits = humanWaitRepository.findByExecutionIdAndStatus(
                            executionId, HumanWaitStatus.PENDING);

                    assertThat(observedExec.getStatus())
                            .as("Execution must still be RUNNING before consumer TX commits")
                            .isEqualTo(WorkflowStatus.RUNNING);
                    assertThat(observedWaits)
                            .as("PENDING human wait must NOT be visible before execution PAUSED commits")
                            .isEmpty();
                });
            } finally {
                allowCommit.countDown();
            }

            consumerFuture.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // Post-commit: both PAUSED and the single PENDING wait are atomically visible.
        WorkflowExecution committedExec = workflowExecutionRepository.findById(executionId).orElseThrow();
        List<HumanWait> committedWaits = humanWaitRepository.findByExecutionIdAndStatus(
                executionId, HumanWaitStatus.PENDING);

        assertThat(committedExec.getStatus()).isEqualTo(WorkflowStatus.PAUSED);
        assertThat(committedWaits).hasSize(1);

        // Immediate operator approval succeeds cleanly with DISPATCHED resume (never FAILED).
        mockMvc.perform(post("/api/v1/human-waits/" + committedWaits.get(0).getId() + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "executionId", executionId,
                                "decision", "APPROVE",
                                "comment", "Approved immediately after atomic pause commit",
                                "payload", Map.of("ticket", "CHG-STEP63-ATOMIC")
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));

        assertThat(workflowExecutionRepository.findById(executionId).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.RUNNING);
    }

    @Test
    void duplicatePausedEventDeliveryIsIdempotentWithoutRollingBackTransaction() {
        long userId = 9632L;
        RunningExecutionFixture fixture = createRunningHitlExecution(userId, "duplicate");
        Long executionId = fixture.execution().getId();

        WorkflowExecutionPausedEvent firstEvent = pausedEventFor(fixture, UUID.randomUUID().toString());
        WorkflowExecutionPausedEvent duplicateEvent = pausedEventFor(fixture, UUID.randomUUID().toString());

        // First delivery creates the wait and marks execution PAUSED.
        executionEventConsumer.consumeWorkflowExecutionPaused(firstEvent);

        List<HumanWait> afterFirst = humanWaitRepository.findByExecutionIdAndStatus(
                executionId, HumanWaitStatus.PENDING);
        assertThat(afterFirst).hasSize(1);
        Long originalWaitId = afterFirst.get(0).getId();

        // Second delivery (duplicate Kafka message) hits PostgreSQL ON CONFLICT DO NOTHING
        // inside the consumer's @Transactional boundary without throwing or aborting the TX.
        executionEventConsumer.consumeWorkflowExecutionPaused(duplicateEvent);

        // Also verify duplicate delivery within the exact same transaction does not poison it.
        TransactionTemplate sameTx = new TransactionTemplate(transactionManager);
        sameTx.executeWithoutResult(status -> {
            executionEventConsumer.consumeWorkflowExecutionPaused(duplicateEvent);
            assertThat(status.isRollbackOnly()).isFalse();
        });

        WorkflowExecution finalExec = workflowExecutionRepository.findById(executionId).orElseThrow();
        List<HumanWait> afterDuplicates = humanWaitRepository.findByExecutionIdAndStatus(
                executionId, HumanWaitStatus.PENDING);

        assertThat(finalExec.getStatus()).isEqualTo(WorkflowStatus.PAUSED);
        assertThat(afterDuplicates).hasSize(1);
        assertThat(afterDuplicates.get(0).getId()).isEqualTo(originalWaitId);
    }
}
