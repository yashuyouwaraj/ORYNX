package com.orynx.execution.runtime;

import com.orynx.execution.handler.PythonRuntimeTaskHandler;
import com.orynx.execution.handler.TaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Workstream C: End-to-end execution-plane integration:
 * Capability discovery -> RuntimeRegistry -> RuntimeResolver -> TaskHandler -> Result & Audit.
 */
class RuntimeCapabilityIntegrationTest {

    @Test
    void fullCapabilityToRuntimeToTaskHandlerFlowEnforcesPolicyAndContext() throws Exception {
        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getPython().setEnabled(true);

        ProcessCommandExecutor runner = (cmd, stdin, env, timeout, maxOut, cancel, cleanup) ->
                new ProcessCommandExecutor.ProcessResult(
                        false, false, 0,
                        "{\"ok\":true,\"stdout\":\"computed\",\"stderr\":\"\",\"result\":{\"sum\":30}}",
                        ""
                );
        PythonSandboxRuntime pyRuntime = new PythonSandboxRuntime(props, runner);
        RuntimeRegistry registry = new RuntimeRegistry(List.of(pyRuntime));
        RuntimeResolver resolver = new RuntimeResolver(registry);

        RuntimeResolver.ResolutionOutcome capMatch = resolver.resolveByCapabilities(Set.of(RuntimeCapability.CODE_EXECUTION));
        assertTrue(capMatch.resolved());
        assertEquals(PythonSandboxRuntime.RUNTIME_ID, capMatch.runtime().descriptor().runtimeId());

        RuntimeResolver.ResolutionOutcome denied = resolver.resolveByCapabilities(Set.of(RuntimeCapability.BROWSER_AUTOMATION));
        assertFalse(denied.resolved());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, denied.failureCategory());

        PythonRuntimeTaskHandler handler = new PythonRuntimeTaskHandler(resolver);
        TaskHandlerRegistry taskRegistry = new TaskHandlerRegistry(List.of(handler));
        TaskHandler resolvedHandler = taskRegistry.resolve("PYTHON_RUNTIME");

        TaskHandlerResult res = resolvedHandler.execute(TaskHandlerContext.builder()
                .userId(7L)
                .workflowId(42L)
                .executionId("exec-99")
                .taskKey("py_step")
                .taskType("PYTHON_RUNTIME")
                .timeoutMs(5000L)
                .executionInput(Map.of("orgRefId", 100L, "missionId", "m-77", "correlationId", "corr-77"))
                .config(Map.of("code", "result = {'sum': 10 + 20}"))
                .build());

        assertTrue(res.isSuccess());
        assertEquals("COMPLETED", res.getOutput().get("status"));
        assertEquals(0, res.getOutput().get("exitCode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) res.getOutput().get("audit");
        assertEquals(7L, audit.get("userId"));
        assertEquals(100L, audit.get("orgRefId"));
        assertEquals("m-77", audit.get("missionId"));
        assertEquals("corr-77", audit.get("correlationId"));
    }
}
