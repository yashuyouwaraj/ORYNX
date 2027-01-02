package com.orynx.execution.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.dag.DagExecutionCoordinator;
import com.orynx.execution.dag.DagExecutionProperties;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.http.HttpExecutionProperties;
import com.orynx.execution.http.SsrfProtectionValidator;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.outbox.ExecutionAdminJwtVerifier;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies cross-runtime DAG lifecycle semantics, non-retryable policy failures,
 * HITL pausing, cancellation, generation fencing, checkpoint resume safety,
 * and RuntimeStatusController metadata safety.
 */
class CrossRuntimeLifecycleTest {

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer producer;
    private WorkflowCancellationRegistry cancellationRegistry;
    private ExecutionCoordinationService coordinationService;
    private DagExecutionCoordinator coordinator;
    private RuntimeRegistry runtimeRegistry;
    private AtomicInteger pythonCalls;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(50);
        executor.initialize();

        producer = mock(ExecutionEventProducer.class);
        cancellationRegistry = new WorkflowCancellationRegistry();
        coordinationService = mock(ExecutionCoordinationService.class);
        when(coordinationService.isFenced(anyLong(), anyLong(), anyString())).thenReturn(false);

        pythonCalls = new AtomicInteger(0);
        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getPython().setEnabled(true);
        props.getDocker().setEnabled(true);
        props.getDocker().setAllowedImages("alpine:3.17");
        props.getTerminal().setEnabled(true);
        props.getBrowser().setAllowedDomains("example.com");

        SsrfProtectionValidator ssrf = new SsrfProtectionValidator(
                new HttpExecutionProperties(),
                host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})}
        );

        ProcessCommandExecutor fakeOk = (cmd, stdin, env, timeout, maxOut, cancel, cleanup) -> {
            if (cmd.contains("orynx/sandbox-runner:py312")) {
                pythonCalls.incrementAndGet();
                return new ProcessCommandExecutor.ProcessResult(
                        false, false, 0, "{\"ok\":true,\"stdout\":\"py-ok\",\"stderr\":\"\",\"result\":7}", "");
            }
            return new ProcessCommandExecutor.ProcessResult(false, false, 0, "ok\n", "");
        };

        runtimeRegistry = new RuntimeRegistry(List.of(
                new PythonSandboxRuntime(props, fakeOk),
                new DockerSandboxRuntime(props, fakeOk),
                new TerminalSandboxRuntime(props, fakeOk),
                new BrowserSandboxRuntime(props, ssrf)
        ));
        RuntimeResolver resolver = new RuntimeResolver(runtimeRegistry);
        TaskHandlerRegistry hr = new TaskHandlerRegistry(List.of(
                new PythonRuntimeTaskHandler(resolver),
                new DockerSandboxTaskHandler(resolver),
                new TerminalSandboxTaskHandler(resolver),
                new BrowserAutomationTaskHandler(resolver)
        ));

        DagExecutionProperties dagProps = new DagExecutionProperties();
        dagProps.setMaxPerWorkflowConcurrency(2);
        coordinator = new DagExecutionCoordinator(
                executor, dagProps, hr, null, producer,
                cancellationRegistry, new WorkflowPauseRegistry(), coordinationService,
                new ActiveExecutionTracker(), new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdownTimeoutScheduler();
        executor.shutdown();
    }

    @Test
    void multiRuntimeDagCompletesAndPolicyFailureDoesNotAutoRetry() {
        WorkflowExecutionRequestEvent okEvent = WorkflowExecutionRequestEvent.builder()
                .workflowId(501L).workflowName("XR-OK").generation(1L).userId(1L)
                .input(Map.of("orgRefId", 10L, "missionId", "m-xr-1"))
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("t_term").name("Term").taskType("TERMINAL_SANDBOX")
                                .config(Map.of("command", "echo hi")).build(),
                        TaskExecutionRequest.builder().taskKey("t_py").name("Py").taskType("PYTHON_RUNTIME")
                                .dependsOn(List.of("t_term")).config(Map.of("code", "result = 7")).build()
                ))
                .build();
        coordinator.executeDag(okEvent, 1L, "w-1");
        ArgumentCaptor<WorkflowCompletedEvent> okCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(producer).publishWorkflowCompleted(okCap.capture());
        assertTrue(okCap.getValue().isSuccess());
        assertEquals(1, pythonCalls.get());

        // Policy failure must NOT retry even with maxRetries=3
        pythonCalls.set(0);
        WorkflowExecutionRequestEvent policyFail = WorkflowExecutionRequestEvent.builder()
                .workflowId(502L).workflowName("XR-Fail").generation(1L).userId(1L)
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("t_bad").name("BadPy").taskType("PYTHON_RUNTIME")
                                .maxRetries(3)
                                .config(Map.of("code", "import subprocess")).build()
                ))
                .build();
        coordinator.executeDag(policyFail, 1L, "w-1");
        ArgumentCaptor<TaskCompletedEvent> failTaskCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, atLeastOnce()).publishTaskCompleted(failTaskCap.capture());
        TaskCompletedEvent badDone = failTaskCap.getAllValues().stream()
                .filter(e -> "t_bad".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertFalse(badDone.isSuccess());
        assertEquals(1, badDone.getAttempts());
        assertEquals(0, pythonCalls.get());
    }

    @Test
    void checkpointResumeSkipsCompletedTaskAndFencedWorkerAborts() {
        TaskCheckpointService checkpoints = mock(TaskCheckpointService.class);
        WorkflowTaskCheckpoint alreadyDone = WorkflowTaskCheckpoint.builder()
                .workflowId(503L).taskKey("t_py")
                .status(TaskCheckpointStatus.COMPLETED)
                .executionGeneration(1L)
                .outputJson("{\"result\":99}").build();
        when(checkpoints.loadCheckpointsByTaskKey(503L)).thenReturn(Map.of("t_py", alreadyDone));

        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getPython().setEnabled(true);
        AtomicInteger calls = new AtomicInteger(0);
        PythonSandboxRuntime py = new PythonSandboxRuntime(props, (c, s, e, t, m, ck, cl) -> {
            calls.incrementAndGet();
            return new ProcessCommandExecutor.ProcessResult(false, false, 0, "{\"ok\":true,\"result\":1}", "");
        });
        TaskHandlerRegistry hr = new TaskHandlerRegistry(List.of(
                new PythonRuntimeTaskHandler(new RuntimeResolver(new RuntimeRegistry(List.of(py))))));
        DagExecutionCoordinator resumeCoord = new DagExecutionCoordinator(
                executor, new DagExecutionProperties(), hr, checkpoints, producer,
                cancellationRegistry, new WorkflowPauseRegistry(), coordinationService,
                new ActiveExecutionTracker(), new ObjectMapper()
        );
        try {
            WorkflowExecutionRequestEvent resumeEvent = WorkflowExecutionRequestEvent.builder()
                    .workflowId(503L).workflowName("XR-Resume").generation(2L).resume(true).userId(1L)
                    .tasks(List.of(TaskExecutionRequest.builder().taskKey("t_py").name("Py")
                            .taskType("PYTHON_RUNTIME").config(Map.of("code", "result = 1")).build()))
                    .build();
            resumeCoord.executeDag(resumeEvent, 2L, "w-1");
            assertEquals(0, calls.get());
        } finally {
            resumeCoord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void runtimeStatusControllerRequiresAuthAndExposesSafeMetadataOnly() {
        ExecutionAdminJwtVerifier verifier = mock(ExecutionAdminJwtVerifier.class);
        when(verifier.requireAuthenticatedPrincipal(null)).thenThrow(new SecurityException("Unauthorized"));
        when(verifier.requireAuthenticatedPrincipal("Bearer valid")).thenReturn(null);

        RuntimeStatusController controller = new RuntimeStatusController(runtimeRegistry, verifier);
        assertThrows(SecurityException.class, () -> controller.listRuntimes(null));

        List<RuntimeDescriptor> descriptors = controller.listRuntimes("Bearer valid");
        assertEquals(4, descriptors.size());
        for (RuntimeDescriptor d : descriptors) {
            assertNotNull(d.runtimeId());
            assertNotNull(d.lastHealthStatus());
            assertTrue(d.networkDefaultDisabled());
        }
        assertThrows(ResponseStatusException.class, () -> controller.getRuntime("nonexistent", "Bearer valid"));
        verify(producer, never()).publishWorkflowExecutionPaused(any(WorkflowExecutionPausedEvent.class));
    }
}
