package com.orynx.orchestrator.chain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        "orynx.chain.poller.enabled=false",
        "orynx.chain.after-commit-wakeup=false",
        "orynx.chain.max-depth=3",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Testcontainers(disabledWithoutDocker = true)
class WorkflowChainingPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_chaining_test")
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
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private WorkflowChainDispatcher chainDispatcher;

    @Autowired
    private WorkflowChainStore chainStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CreateWorkflowTaskRequest echoTask(String key) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey(key);
        task.setName("Task " + key);
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hello"));
        return task;
    }

    private Workflow createWorkflow(long userId, String name, Long dependsOnId, boolean autoTrigger, Integer maxConcurrent) {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Chaining test");
        req.setDependsOnWorkflowId(dependsOnId);
        req.setAutoTriggerOnDependency(autoTrigger ? Boolean.TRUE : Boolean.FALSE);
        req.setTasks(List.of(echoTask("echo")));
        Workflow wf = workflowService.createWorkflow(req, userId);
        if (maxConcurrent != null) {
            wf.setMaxConcurrentExecutions(maxConcurrent);
            wf = workflowRepository.save(wf);
        }
        return wf;
    }

    private long countOutboxRequests(Long workflowId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orchestrator_outbox_events WHERE aggregate_id = ? AND event_type = 'WorkflowExecutionRequestEvent'",
                Long.class,
                String.valueOf(workflowId)
        );
        return count != null ? count : 0L;
    }

    private long countDispatchRows(Long parentExecutionId, Long childWorkflowId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM workflow_chain_dispatches WHERE parent_execution_id = ? AND child_workflow_id = ?",
                Long.class,
                parentExecutionId,
                childWorkflowId
        );
        return count != null ? count : 0L;
    }

    @Test
    void optInCompletionTriggersChildOnLatestVersionAndIgnoresDuplicateCompletion() throws Exception {
        long userId = 401L;
        Workflow parent = createWorkflow(userId, "Parent WF", null, false, 5);
        Workflow optedInChild = createWorkflow(userId, "OptedIn Child WF", parent.getId(), true, 5);
        Workflow nonOptedChild = createWorkflow(userId, "GateOnly Child WF", parent.getId(), false, 5);

        // Bump optedInChild to v2 before parent completes -> dispatch must use v2
        UpdateWorkflowRequest v2Req = new UpdateWorkflowRequest();
        v2Req.setName("OptedIn Child WF v2");
        v2Req.setGoal("Updated");
        v2Req.setExpectedVersion(1);
        v2Req.setDependsOnWorkflowId(parent.getId());
        v2Req.setAutoTriggerOnDependency(true);
        v2Req.setTasks(List.of(echoTask("echo-v2")));
        workflowService.updateWorkflow(optedInChild.getId(), v2Req, userId);

        // Start two concurrent parent executions; complete #1 while #2 is still RUNNING
        WorkflowExecutionResponse parentExec1 = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);

        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec1.getId(), parent.getName(), true, parentExec1.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        // Duplicate WorkflowCompletedEvent delivery must not enqueue a second dispatch
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec1.getId(), parent.getName(), true, parentExec1.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        assertThat(countDispatchRows(parentExec1.getId(), optedInChild.getId())).isEqualTo(1L);
        assertThat(countDispatchRows(parentExec1.getId(), nonOptedChild.getId())).isZero();

        int dispatched = chainDispatcher.pollAndDispatchOnce("test-worker-1");
        assertThat(dispatched).isEqualTo(1);

        List<WorkflowExecution> childExecs = workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(optedInChild.getId());
        assertThat(childExecs).hasSize(1);
        WorkflowExecution childExec = childExecs.get(0);
        assertThat(childExec.getVersionNumber()).isEqualTo(2);
        assertThat(childExec.getParentExecutionId()).isEqualTo(parentExec1.getId());
        assertThat(childExec.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(childExec.getChainDepth()).isEqualTo(1);
        assertThat(childExec.getIdempotencyKey()).isEqualTo("wf-chain:" + parentExec1.getId() + ":" + optedInChild.getId());

        JsonNode triggerNode = objectMapper.readTree(childExec.getInputJson()).get("_trigger");
        assertThat(triggerNode.get("source").asText()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(triggerNode.get("parentWorkflowId").asLong()).isEqualTo(parent.getId());
        assertThat(triggerNode.get("parentExecutionId").asLong()).isEqualTo(parentExec1.getId());
        assertThat(triggerNode.get("parentVersionNumber").asInt()).isEqualTo(1);
        assertThat(triggerNode.get("completedAt").asLong()).isPositive();

        assertThat(countOutboxRequests(optedInChild.getId())).isEqualTo(1L);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(nonOptedChild.getId())).isEmpty();
    }

    @Test
    void failedAndCancelledParentExecutionsDoNotTriggerChildren() {
        long userId = 402L;
        Workflow parent = createWorkflow(userId, "Fail Parent", null, false, 5);
        Workflow child = createWorkflow(userId, "Fail Child", parent.getId(), true, 5);

        WorkflowExecutionResponse failedExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), failedExec.getId(), parent.getName(), false, failedExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        WorkflowExecutionResponse cancelledExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        workflowService.cancelExecution(parent.getId(), cancelledExec.getId(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), cancelledExec.getId(), parent.getName(), true, cancelledExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        assertThat(countDispatchRows(failedExec.getId(), child.getId())).isZero();
        assertThat(countDispatchRows(cancelledExec.getId(), child.getId())).isZero();
        assertThat(chainDispatcher.pollAndDispatchOnce("test-worker-fail")).isZero();
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId())).isEmpty();
    }

    @Test
    void concurrentWorkersDispatchOnlyOnceAndCrashLeaseRecoveryWorks() throws Exception {
        long userId = 403L;
        Workflow parent = createWorkflow(userId, "Concurrent Parent", null, false, 5);
        Workflow child = createWorkflow(userId, "Concurrent Child", parent.getId(), true, 5);

        WorkflowExecutionResponse parentExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec.getId(), parent.getName(), true, parentExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> callables = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String worker = "worker-" + i;
                callables.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return chainDispatcher.pollAndDispatchOnce(worker);
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> c : callables) {
                futures.add(pool.submit(c));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int totalDispatched = 0;
            for (Future<Integer> f : futures) {
                totalDispatched += f.get(15, TimeUnit.SECONDS);
            }
            assertThat(totalDispatched).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId())).hasSize(1);
        assertThat(countOutboxRequests(child.getId())).isEqualTo(1L);

        // Simulated crashed worker with expired CLAIMED lease is reclaimed by another worker
        WorkflowExecutionResponse parentExec2 = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec2.getId(), parent.getName(), true, parentExec2.getExecutionGeneration(), UUID.randomUUID().toString())
        );
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET status = 'CLAIMED', locked_by = 'dead-worker', locked_until = NOW() - INTERVAL '10 seconds' WHERE parent_execution_id = ? AND child_workflow_id = ?",
                parentExec2.getId(),
                child.getId()
        );

        int recovered = chainDispatcher.pollAndDispatchOnce("recovery-worker");
        assertThat(recovered).isEqualTo(1);
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId())).hasSize(2);
        assertThat(countOutboxRequests(child.getId())).isEqualTo(2L);
    }

    @Test
    void retriesIsolateSiblingFailuresAndEnforceOwnershipCyclesAndDepthLimit() {
        long userId = 404L;
        long otherUserId = 405L;

        Workflow parent = createWorkflow(userId, "Depth Parent", null, false, 5);
        Workflow blockedChild = createWorkflow(userId, "Blocked Child", parent.getId(), true, 1);
        Workflow healthyChild = createWorkflow(userId, "Healthy Child", parent.getId(), true, 5);

        // Cross-owner dependency rejected
        assertThatThrownBy(() -> createWorkflow(otherUserId, "Cross Owner Child", parent.getId(), true, 5))
                .isInstanceOf(Exception.class);

        // Multi-hop cycle A -> B -> A rejected on update
        UpdateWorkflowRequest cycleReq = new UpdateWorkflowRequest();
        cycleReq.setName("Cycle Parent");
        cycleReq.setGoal("Cycle");
        cycleReq.setExpectedVersion(1);
        cycleReq.setDependsOnWorkflowId(healthyChild.getId());
        cycleReq.setAutoTriggerOnDependency(true);
        cycleReq.setTasks(List.of(echoTask("echo")));
        assertThatThrownBy(() -> workflowService.updateWorkflow(parent.getId(), cycleReq, userId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Dependency cycle detected");

        // Occupy blockedChild's single concurrency slot so chain dispatch hits transient failure
        WorkflowExecutionResponse blockingExec = workflowService.startChainedExecution(
                blockedChild.getId(), new StartWorkflowExecutionRequest(), userId, "seed-blocking-slot", null, 0
        );

        WorkflowExecutionResponse parentExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec.getId(), parent.getName(), true, parentExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        int firstPass = chainDispatcher.pollAndDispatchOnce("sibling-worker-1");
        assertThat(firstPass).isEqualTo(1); // healthyChild succeeded despite blockedChild failing

        String blockedStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM workflow_chain_dispatches WHERE parent_execution_id = ? AND child_workflow_id = ?",
                String.class,
                parentExec.getId(),
                blockedChild.getId()
        );
        String healthyStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM workflow_chain_dispatches WHERE parent_execution_id = ? AND child_workflow_id = ?",
                String.class,
                parentExec.getId(),
                healthyChild.getId()
        );
        assertThat(blockedStatus).isEqualTo("RETRY_WAIT");
        assertThat(healthyStatus).isEqualTo("DISPATCHED");

        // Finish blockingExec and make RETRY_WAIT due -> retry succeeds cleanly
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(blockedChild.getId(), blockingExec.getId(), blockedChild.getName(), true, blockingExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET next_attempt_at = NOW() - INTERVAL '1 second' WHERE parent_execution_id = ? AND child_workflow_id = ?",
                parentExec.getId(),
                blockedChild.getId()
        );
        int retryPass = chainDispatcher.pollAndDispatchOnce("sibling-worker-2");
        assertThat(retryPass).isEqualTo(1);
        assertThat(countOutboxRequests(blockedChild.getId())).isEqualTo(2L);

        // Enforce maxChainDepth=3: a parent execution already at depth=3 marks child dispatch as SKIPPED
        WorkflowExecutionResponse depth3ParentExec = workflowService.startChainedExecution(
                parent.getId(), new StartWorkflowExecutionRequest(), userId, "wf-chain:manual-depth-seed", null, 3
        );
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), depth3ParentExec.getId(), parent.getName(), true, depth3ParentExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );
        String depthLimitedStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM workflow_chain_dispatches WHERE parent_execution_id = ? AND child_workflow_id = ?",
                String.class,
                depth3ParentExec.getId(),
                healthyChild.getId()
        );
        assertThat(depthLimitedStatus).isEqualTo("SKIPPED");
        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(healthyChild.getId())).hasSize(1);
    }

    @Test
    void crashAfterChildExecutionCommittedReclaimsWithoutDuplicateExecutionOrOutbox() {
        long userId = 406L;
        Workflow parent = createWorkflow(userId, "Crash-After-Start Parent", null, false, 5);
        Workflow child = createWorkflow(userId, "Crash-After-Start Child", parent.getId(), true, 5);

        WorkflowExecutionResponse parentExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec.getId(), parent.getName(), true, parentExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        // Simulate worker-1 starting child execution + writing outbox, then crashing before markDispatched
        String idemKey = WorkflowChainDispatcher.buildIdempotencyKey(parentExec.getId(), child.getId());
        StartWorkflowExecutionRequest childReq = new StartWorkflowExecutionRequest();
        childReq.setInput(Map.of("_trigger", Map.of(
                "source", "WORKFLOW_CHAIN",
                "parentWorkflowId", parent.getId(),
                "parentExecutionId", parentExec.getId()
        )));
        WorkflowExecutionResponse firstChildExec = workflowService.startChainedExecution(
                child.getId(), childReq, userId, idemKey, parentExec.getId(), 1
        );
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET status = 'CLAIMED', locked_by = 'crashed-after-start-worker', locked_until = NOW() - INTERVAL '10 seconds' WHERE parent_execution_id = ? AND child_workflow_id = ?",
                parentExec.getId(),
                child.getId()
        );

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId())).hasSize(1);
        assertThat(countOutboxRequests(child.getId())).isEqualTo(1L);

        int recovered = chainDispatcher.pollAndDispatchOnce("recovery-worker-2");
        assertThat(recovered).isEqualTo(1);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, child_execution_id, locked_by FROM workflow_chain_dispatches WHERE parent_execution_id = ? AND child_workflow_id = ?",
                parentExec.getId(),
                child.getId()
        );
        assertThat(row.get("status")).isEqualTo("DISPATCHED");
        assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("child_execution_id")).longValue()).isEqualTo(firstChildExec.getId());
        assertThat(row.get("locked_by")).isNull();

        assertThat(workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(child.getId())).hasSize(1);
        assertThat(countOutboxRequests(child.getId())).isEqualTo(1L);
    }

    @Test
    void repeatedExpiredLeaseCrashesExhaustMaxAttemptsAndTransitionToFailed() {
        long userId = 407L;
        Workflow parent = createWorkflow(userId, "Poison Parent", null, false, 5);
        Workflow child = createWorkflow(userId, "Poison Child", parent.getId(), true, 5);

        WorkflowExecutionResponse parentExec = workflowService.startExecution(parent.getId(), new StartWorkflowExecutionRequest(), userId);
        executionEventConsumer.consumeWorkflowCompleted(
                new WorkflowCompletedEvent(parent.getId(), parentExec.getId(), parent.getName(), true, parentExec.getExecutionGeneration(), UUID.randomUUID().toString())
        );

        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET max_attempts = 3 WHERE parent_execution_id = ? AND child_workflow_id = ?",
                parentExec.getId(),
                child.getId()
        );

        // Initial claim from PENDING does not increment attempt_count (0 -> 0)
        List<WorkflowChainDispatch> initialClaim = chainStore.claimBatch("crash-worker-1", 10, 30L);
        assertThat(initialClaim).hasSize(1);
        assertThat(initialClaim.get(0).attemptCount()).isZero();

        // Crash #1: expired lease reclaim increments attempt_count (0 -> 1)
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET locked_until = NOW() - INTERVAL '10 seconds' WHERE id = ?",
                initialClaim.get(0).id()
        );
        List<WorkflowChainDispatch> reclaim1 = chainStore.claimBatch("crash-worker-2", 10, 30L);
        assertThat(reclaim1).hasSize(1);
        assertThat(reclaim1.get(0).attemptCount()).isEqualTo(1);

        // Crash #2: expired lease reclaim increments attempt_count (1 -> 2)
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET locked_until = NOW() - INTERVAL '10 seconds' WHERE id = ?",
                initialClaim.get(0).id()
        );
        List<WorkflowChainDispatch> reclaim2 = chainStore.claimBatch("crash-worker-3", 10, 30L);
        assertThat(reclaim2).hasSize(1);
        assertThat(reclaim2.get(0).attemptCount()).isEqualTo(2);

        // Crash #3: (attempt_count + 1 == 3 >= max_attempts) -> exhausted to FAILED, nothing claimed
        jdbcTemplate.update(
                "UPDATE workflow_chain_dispatches SET locked_until = NOW() - INTERVAL '10 seconds' WHERE id = ?",
                initialClaim.get(0).id()
        );
        List<WorkflowChainDispatch> reclaim3 = chainStore.claimBatch("crash-worker-4", 10, 30L);
        assertThat(reclaim3).isEmpty();

        Map<String, Object> finalRow = jdbcTemplate.queryForMap(
                "SELECT status, attempt_count, locked_by, locked_until, last_error FROM workflow_chain_dispatches WHERE id = ?",
                initialClaim.get(0).id()
        );
        assertThat(finalRow.get("status")).isEqualTo("FAILED");
        assertThat(((Number) finalRow.get("attempt_count")).intValue()).isEqualTo(3);
        assertThat(finalRow.get("locked_by")).isNull();
        assertThat(finalRow.get("locked_until")).isNull();
        assertThat((String) finalRow.get("last_error")).contains("max attempts exhausted");
    }
}
