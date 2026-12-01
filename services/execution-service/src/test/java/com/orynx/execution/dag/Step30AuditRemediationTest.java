package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.TaskSkipReason;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.http.HttpCallTaskHandler;
import com.orynx.execution.http.HttpExecutionProperties;
import com.orynx.execution.http.SsrfProtectionValidator;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deterministic regression tests for Step 30 independent audit findings:
 * - S30-M-01: Recovery failure state propagation & FAILED checkpoint restoration.
 * - S30-M-02: SKIPPED & FAILED checkpoint immutability in TaskCheckpointService & DagExecutionCoordinator.
 * - S30-m-01: Strict safe HTTP response header allowlist in HttpCallTaskHandler.
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class Step30AuditRemediationTest {

    private HttpServer server;
    private int port;
    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer eventProducer;
    private TaskCheckpointService checkpointService;
    private DagExecutionCoordinator coordinator;
    private HttpCallTaskHandler httpHandler;

    private final AtomicInteger sideEffectHits = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        sideEffectHits.set(0);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();

        server.createContext("/side-effect", ex -> {
            sideEffectHits.incrementAndGet();
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/sensitive-headers", ex -> {
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.getResponseHeaders().add("ETag", "\"v1\"");
            ex.getResponseHeaders().add("X-Request-ID", "req-123");
            ex.getResponseHeaders().add("X-RateLimit-Remaining", "99");
            // Sensitive headers that MUST be excluded by strict allowlist
            ex.getResponseHeaders().add("Authorization", "Bearer leaked-auth");
            ex.getResponseHeaders().add("Proxy-Authorization", "Basic leaked-proxy");
            ex.getResponseHeaders().add("Set-Cookie", "sid=leaked-cookie");
            ex.getResponseHeaders().add("Cookie", "sid=leaked-req-cookie");
            ex.getResponseHeaders().add("X-API-Key", "leaked-api-key");
            ex.getResponseHeaders().add("X-Auth-Token", "leaked-auth-token");
            ex.getResponseHeaders().add("X-Access-Token", "leaked-access-token");
            ex.getResponseHeaders().add("X-Session-Token", "leaked-session-token");
            ex.getResponseHeaders().add("X-CSRF-Token", "leaked-csrf-token");
            ex.getResponseHeaders().add("X-XSRF-Token", "leaked-xsrf-token");
            byte[] resp = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        HttpExecutionProperties httpProps = new HttpExecutionProperties();
        SsrfProtectionValidator validator = new SsrfProtectionValidator(httpProps) {
            @Override
            public ValidatedTarget validateUri(URI u) {
                if (u != null && "rem.mock.local".equals(u.getHost())) {
                    return new ValidatedTarget(u, "rem.mock.local", port, InetAddress.getLoopbackAddress(), false);
                }
                return super.validateUri(u);
            }
        };

        httpHandler = new HttpCallTaskHandler(validator, httpProps, null);
        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(),
                new EchoTaskHandler(),
                new TransformTaskHandler(),
                httpHandler
        ));

        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("step30-rem-");
        executor.initialize();

        eventProducer = mock(ExecutionEventProducer.class);
        checkpointService = mock(TaskCheckpointService.class);
        when(checkpointService.markTaskRunning(any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(true);
        when(checkpointService.loadCheckpointsByTaskKey(any())).thenReturn(Map.of());
        when(checkpointService.findCheckpoint(any(), any())).thenReturn(Optional.empty());

        coordinator = new DagExecutionCoordinator(
                executor,
                new DagExecutionProperties(),
                registry,
                checkpointService,
                eventProducer,
                new WorkflowCancellationRegistry(),
                new WorkflowPauseRegistry(),
                mock(ExecutionCoordinationService.class),
                new ActiveExecutionTracker(),
                new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        if (coordinator != null) coordinator.shutdownTimeoutScheduler();
        if (executor != null) executor.shutdown();
        if (server != null) server.stop(0);
    }

    // =========================================================================
    // S30-M-01: Recovery Failure State & FAILED Checkpoint Restoration
    // =========================================================================

    @Test
    void s30M01_recoveryRestoresFailedCheckpointWithoutReExecutionAndPreservesFailureWhenParallelWorkRemains() {
        // Prior run: B FAILED, C was SKIPPED (DEPENDENCY_FAILED), independent parallel task D still pending
        Map<String, WorkflowTaskCheckpoint> prior = Map.of(
                "B", WorkflowTaskCheckpoint.builder()
                        .workflowId(4001L).taskKey("B").status(TaskCheckpointStatus.FAILED)
                        .executionGeneration(1L).errorMessage("Terminal error").build(),
                "C", WorkflowTaskCheckpoint.builder()
                        .workflowId(4001L).taskKey("C").status(TaskCheckpointStatus.SKIPPED)
                        .skipReason(TaskSkipReason.DEPENDENCY_FAILED).executionGeneration(1L).build()
        );
        when(checkpointService.loadCheckpointsByTaskKey(9101L)).thenReturn(prior);

        WorkflowExecutionRequestEvent recovery = WorkflowExecutionRequestEvent.builder()
                .workflowId(4001L).workflowName("Partial-Failure-Recovery").userId(7L).executionId(9101L)
                .executionMode("RECOVERY")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("B").name("Failed HTTP").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1)
                                .config(Map.of("method", "POST", "url", "http://rem.mock.local:" + port + "/side-effect")).build(),
                        TaskExecutionRequest.builder().taskKey("C").name("Dependent").taskType("NOOP")
                                .dependsOn(List.of("B")).executionOrder(2).build(),
                        TaskExecutionRequest.builder().taskKey("D").name("Independent Parallel").taskType("NOOP")
                                .dependsOn(List.of()).executionOrder(3).build()
                )).build();

        coordinator.executeDag(recovery, 2L, "worker-2");

        // B MUST NOT be re-executed
        assertThat(sideEffectHits.get()).as("Previously FAILED HTTP_CALL must never re-execute on recovery").isZero();

        // Even though D completed successfully, workflow MUST settle as FAILED!
        ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap.capture());
        assertThat(wfCap.getValue().isSuccess()).isFalse();

        // D ran and succeeded
        ArgumentCaptor<TaskCompletedEvent> tc = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(1)).publishTaskCompleted(tc.capture());
        assertThat(tc.getValue().getTaskKey()).isEqualTo("D");
        assertThat(tc.getValue().isSuccess()).isTrue();
    }

    @Test
    void s30M01_recoveryWithDependencyFailedSkipOnlyAndUnfinishedParallelTaskPreservesWorkflowFailure() {
        Map<String, WorkflowTaskCheckpoint> prior = Map.of(
                "C", WorkflowTaskCheckpoint.builder()
                        .workflowId(4002L).taskKey("C").status(TaskCheckpointStatus.SKIPPED)
                        .skipReason(TaskSkipReason.DEPENDENCY_FAILED).executionGeneration(1L).build()
        );
        when(checkpointService.loadCheckpointsByTaskKey(9102L)).thenReturn(prior);

        WorkflowExecutionRequestEvent recovery = WorkflowExecutionRequestEvent.builder()
                .workflowId(4002L).workflowName("DepFailed-Parallel").userId(7L).executionId(9102L)
                .executionMode("RECOVERY")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("C").name("DepFailed").taskType("NOOP")
                                .dependsOn(List.of()).executionOrder(1).build(),
                        TaskExecutionRequest.builder().taskKey("D").name("Parallel OK").taskType("NOOP")
                                .dependsOn(List.of()).executionOrder(2).build()
                )).build();

        coordinator.executeDag(recovery, 2L, "worker-2");

        ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap.capture());
        assertThat(wfCap.getValue().isSuccess()).isFalse();
    }

    // =========================================================================
    // S30-M-02: SKIPPED & FAILED Checkpoint Immutability
    // =========================================================================

    @Test
    void s30M02_taskCheckpointServiceRefusesTransitionFromSkippedOrFailedToRunning() {
        WorkflowTaskCheckpointRepository repo = mock(WorkflowTaskCheckpointRepository.class);
        TaskCheckpointService realService = new TaskCheckpointService(repo);

        for (TaskSkipReason reason : TaskSkipReason.values()) {
            WorkflowTaskCheckpoint skippedCp = WorkflowTaskCheckpoint.builder()
                    .workflowId(5001L).taskKey("skip-" + reason.name())
                    .status(TaskCheckpointStatus.SKIPPED).skipReason(reason)
                    .executionGeneration(1L).build();
            when(repo.findByWorkflowIdAndTaskKeyForUpdate(5001L, "skip-" + reason.name()))
                    .thenReturn(Optional.of(skippedCp));

            boolean shouldRun = realService.markTaskRunning(
                    5001L, "skip-" + reason.name(), "SkipTask", "HTTP_CALL", 1, "[]", 2L, "w2", 1);

            assertThat(shouldRun).as("markTaskRunning must refuse %s checkpoint", reason).isFalse();
            assertThat(skippedCp.getStatus()).isEqualTo(TaskCheckpointStatus.SKIPPED);
            assertThat(skippedCp.getSkipReason()).isEqualTo(reason);
            verify(repo, never()).save(skippedCp);
        }

        // Also refuses FAILED -> RUNNING
        WorkflowTaskCheckpoint failedCp = WorkflowTaskCheckpoint.builder()
                .workflowId(5001L).taskKey("failed-task")
                .status(TaskCheckpointStatus.FAILED).executionGeneration(1L).build();
        when(repo.findByWorkflowIdAndTaskKeyForUpdate(5001L, "failed-task")).thenReturn(Optional.of(failedCp));
        boolean shouldRunFailed = realService.markTaskRunning(
                5001L, "failed-task", "FailTask", "HTTP_CALL", 2, "[]", 2L, "w2", 1);
        assertThat(shouldRunFailed).isFalse();
        assertThat(failedCp.getStatus()).isEqualTo(TaskCheckpointStatus.FAILED);
        verify(repo, never()).save(failedCp);
    }

    @Test
    void s30M02_coordinatorHandlesDuplicateSkippedCheckpointWithoutExecutingSideEffectOrMarkingSuccess() {
        // Simulate race where markTaskRunning returns false because row is already SKIPPED(BRANCH_SKIPPED)
        when(checkpointService.markTaskRunning(eq(9103L), eq("branchSkip"), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(false);
        when(checkpointService.findCheckpoint(9103L, "branchSkip")).thenReturn(Optional.of(
                WorkflowTaskCheckpoint.builder()
                        .workflowId(4003L).taskKey("branchSkip")
                        .status(TaskCheckpointStatus.SKIPPED)
                        .skipReason(TaskSkipReason.BRANCH_SKIPPED)
                        .errorMessage("Skipped because 'when' condition evaluated to false")
                        .executionGeneration(1L).build()
        ));

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(4003L).workflowName("Dup-Skip-Race").userId(7L).executionId(9103L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("branchSkip").name("Branch Skip").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1)
                                .config(Map.of("method", "POST", "url", "http://rem.mock.local:" + port + "/side-effect")).build()
                )).build();

        coordinator.executeDag(event, 1L, "worker-1");

        assertThat(sideEffectHits.get()).as("Skipped HTTP_CALL must not execute external side effect").isZero();
        ArgumentCaptor<TaskCompletedEvent> tc = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer).publishTaskCompleted(tc.capture());
        assertThat(tc.getValue().isSuccess()).isFalse();
        assertThat(tc.getValue().isSkipped()).isTrue();
        assertThat(tc.getValue().getSkipReason()).isEqualTo(TaskSkipReason.BRANCH_SKIPPED.name());
    }

    // =========================================================================
    // S30-m-01: Strict Safe HTTP Response Header Allowlist
    // =========================================================================

    @Test
    void s30m01_responseHeaderAllowlistExcludesAllSensitiveHeadersAndPreservesApprovedMetadata() throws Exception {
        TaskHandlerResult res = httpHandler.execute(TaskHandlerContext.builder()
                .workflowId(4010L).runExecutionId(9200L).userId(7L).generation(1L).taskKey("hdr-test")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", "http://rem.mock.local:" + port + "/sensitive-headers"))
                .build());

        assertThat(res.isSuccess()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, String> headers = (Map<String, String>) res.getOutput().get("headers");
        assertThat(headers).isNotNull();

        // Approved metadata headers preserved
        assertThat(headers).containsEntry("content-type", "application/json");
        assertThat(headers).containsEntry("etag", "\"v1\"");
        assertThat(headers).containsEntry("x-request-id", "req-123");
        assertThat(headers).containsEntry("x-ratelimit-remaining", "99");

        // All 10 sensitive headers strictly excluded
        assertThat(headers).doesNotContainKeys(
                "authorization", "proxy-authorization", "set-cookie", "cookie",
                "x-api-key", "x-auth-token", "x-access-token",
                "x-session-token", "x-csrf-token", "x-xsrf-token"
        );
        assertThat(String.valueOf(res.getOutput())).doesNotContain("leaked-");
    }
}
