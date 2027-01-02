package com.orynx.execution.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.dag.DagExecutionCoordinator;
import com.orynx.execution.dag.DagExecutionProperties;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.TaskStartedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.PythonRuntimeTaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Live end-to-end verification using the dedicated orynx/sandbox-runner:py312 image (--pull=never)
 * through DagExecutionCoordinator -> TaskHandlerRegistry -> PythonRuntimeTaskHandler -> PythonSandboxRuntime.
 */
class PythonLiveContainerIntegrationTest {

    private RuntimeProperties props;
    private PythonSandboxRuntime pyRuntime;
    private PythonRuntimeTaskHandler handler;
    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer producer;
    private WorkflowCancellationRegistry cancellationRegistry;
    private DagExecutionCoordinator coordinator;

    @BeforeEach
    void setUp() {
        props = new RuntimeProperties();
        props.setEnabled(true);
        props.getPython().setEnabled(true);
        props.getPython().setImage("orynx/sandbox-runner:py312");
        props.getPython().setPullPolicy("never");
        props.getPython().setTimeoutMs(8_000L);
        props.getPython().setMaxMemoryMb(128);
        props.getPython().setMaxCpuCores(0.5);
        props.getPython().setMaxPids(32);

        pyRuntime = new PythonSandboxRuntime(props, new DefaultProcessCommandExecutor());
        RuntimeResolver resolver = new RuntimeResolver(new RuntimeRegistry(List.of(pyRuntime)));
        handler = new PythonRuntimeTaskHandler(resolver);

        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(20);
        executor.initialize();

        producer = mock(ExecutionEventProducer.class);
        cancellationRegistry = new WorkflowCancellationRegistry();
        ExecutionCoordinationService coordinationService = mock(ExecutionCoordinationService.class);
        when(coordinationService.isFenced(anyLong(), anyLong(), anyString())).thenReturn(false);

        DagExecutionProperties dagProps = new DagExecutionProperties();
        dagProps.setMaxPerWorkflowConcurrency(2);
        coordinator = new DagExecutionCoordinator(
                executor, dagProps, new TaskHandlerRegistry(List.of(handler)), null, producer,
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
    void fullDagExecutesArithmeticJsonIoAndEmitsArtifactInRealPythonContainer() {
        TaskExecutionRequest task = TaskExecutionRequest.builder()
                .taskKey("py_compute")
                .name("Python Compute")
                .taskType("PYTHON_RUNTIME")
                .timeoutMs(8_000L)
                .config(Map.of(
                        "code", "print('hello-py'); result = {'answer': input_data['x'] * 2, 'ok': True}",
                        "input", Map.of("x", 21),
                        "emitArtifact", true,
                        "artifactName", "compute-out.json"
                ))
                .build();

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(901L)
                .workflowName("Python-Live-DAG")
                .generation(1L)
                .userId(7L)
                .input(Map.of("orgRefId", 10L, "missionId", "m-py-1", "correlationId", "corr-py-1"))
                .tasks(List.of(task))
                .build();

        coordinator.executeDag(event, 1L, "test-worker");

        verify(producer, atLeastOnce()).publishTaskStarted(any(TaskStartedEvent.class));
        ArgumentCaptor<TaskCompletedEvent> taskDoneCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer).publishTaskCompleted(taskDoneCap.capture());
        assertTrue(taskDoneCap.getValue().isSuccess());
        assertEquals("py_compute", taskDoneCap.getValue().getTaskKey());

        ArgumentCaptor<WorkflowCompletedEvent> wfDoneCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(producer).publishWorkflowCompleted(wfDoneCap.capture());
        assertTrue(wfDoneCap.getValue().isSuccess());
        assertEquals(901L, wfDoneCap.getValue().getWorkflowId());

        // Direct handler check for structured output + emittedArtifacts
        TaskHandlerResult direct = handler.execute(TaskHandlerContext.builder()
                .userId(7L).workflowId(901L).executionId("exec-py-live-2").taskKey("py_art").taskType("PYTHON_RUNTIME")
                .executionInput(Map.of("orgRefId", 10L, "missionId", "m-py-1"))
                .config(Map.of(
                        "code", "import json; print('ok'); result = {'sum': 19 + 23}",
                        "emitArtifact", true,
                        "artifactName", "sum.json"
                ))
                .build());
        assertTrue(direct.isSuccess());
        assertEquals(Map.of("sum", 42), direct.getOutput().get("result"));
        assertTrue(String.valueOf(direct.getOutput().get("stdout")).contains("ok"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> arts = (List<Map<String, Object>>) direct.getOutput().get("emittedArtifacts");
        assertThat(arts).hasSize(1);
        assertEquals("sum.json", arts.get(0).get("fileName"));
        assertEquals("application/json", arts.get(0).get("contentType"));
        assertEquals("m-py-1", arts.get(0).get("missionId"));
        assertEquals(10L, arts.get(0).get("orgRefId"));
    }

    @Test
    void negativeSecurityAndIsolationCasesAreContainedInRealPythonContainer() {
        RuntimeExecutionContext ctx = new RuntimeExecutionContext(
                7L, 10L, "m-sec", 902L, "exec-py-sec", "t-sec", "corr-sec", () -> false);

        // 1. Infinite loop -> TIMEOUT
        RuntimeExecutionResult timeoutRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "while True: pass"),
                new RuntimeExecutionPolicy(2_000L, 128, 0.5, 32, 65_536, false,
                        java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), true, 0L),
                ctx));
        assertFalse(timeoutRes.success());
        assertThat(timeoutRes.failureCategory()).isIn(RuntimeFailureCategory.TIMEOUT, RuntimeFailureCategory.EXECUTION_ERROR);

        // 2. Memory exhaustion
        RuntimeExecutionResult memRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "a = bytearray(512 * 1024 * 1024); result = len(a)"),
                null, ctx));
        assertFalse(memRes.success());
        assertThat(memRes.failureCategory()).isIn(RuntimeFailureCategory.RESOURCE_LIMIT, RuntimeFailureCategory.EXECUTION_ERROR);

        // 3. Subprocess / policy blocked
        RuntimeExecutionResult subRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "import subprocess; result = 1"), null, ctx));
        assertFalse(subRes.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, subRes.failureCategory());

        // 4. Host filesystem / path traversal
        RuntimeExecutionResult fsRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "result = open('/etc/passwd').read()"), null, ctx));
        assertFalse(fsRes.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, fsRes.failureCategory());

        // 5. Docker socket
        RuntimeExecutionResult sockRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "result = open('/var/run/docker.sock').read()"), null, ctx));
        assertFalse(sockRes.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, sockRes.failureCategory());

        // 6. Network access (blocked by AST import guard and --network=none)
        RuntimeExecutionResult netRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "import socket; s = socket.create_connection(('1.1.1.1', 80), 1)"), null, ctx));
        assertFalse(netRes.success());
        assertThat(netRes.failureCategory()).isIn(RuntimeFailureCategory.POLICY_DENIED, RuntimeFailureCategory.EXECUTION_ERROR);

        // 7. Environment-variable secret isolation (container has no host PATH/SECRET/TOKEN)
        RuntimeExecutionResult envRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "import os; result = list(os.environ.keys())"), null, ctx));
        // Even if 'os' is blocked by AST import allowlist, that's an even stronger containment.
        if (envRes.success()) {
            String out = String.valueOf(envRes.output().get("result"));
            assertFalse(out.contains("SECRET"));
            assertFalse(out.contains("TOKEN"));
            assertFalse(out.contains("PASSWORD"));
        } else {
            assertEquals(RuntimeFailureCategory.POLICY_DENIED, envRes.failureCategory());
        }

        // 8. Cross-org mismatch
        RuntimeExecutionResult crossOrg = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "result = 1", "orgRefId", 999L), null, ctx));
        assertFalse(crossOrg.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, crossOrg.failureCategory());

        // 9. Cancellation
        AtomicBoolean cancelled = new AtomicBoolean(true);
        RuntimeExecutionResult cancelRes = pyRuntime.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute",
                Map.of("code", "result = 1"), null,
                new RuntimeExecutionContext(7L, 10L, "m-sec", 902L, "exec-py-cancel", "t-c", "corr-c", cancelled::get)));
        assertFalse(cancelRes.success());
        assertEquals(RuntimeFailureCategory.CANCELLED, cancelRes.failureCategory());

        // 10. Disabled runtime
        RuntimeProperties disabledProps = new RuntimeProperties();
        PythonSandboxRuntime disabledPy = new PythonSandboxRuntime(disabledProps, new DefaultProcessCommandExecutor());
        RuntimeExecutionResult disRes = disabledPy.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "result = 1"), null, ctx));
        assertFalse(disRes.success());
        assertEquals(RuntimeFailureCategory.RUNTIME_DISABLED, disRes.failureCategory());
    }
}
