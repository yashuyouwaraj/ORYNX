package com.orynx.execution.runtime;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.handler.TerminalSandboxTaskHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Live isolated container verification for TerminalSandboxRuntime using cached alpine:3.17 (--pull=never).
 * Commands are NEVER executed on the host shell.
 */
class TerminalLiveContainerIntegrationTest {

    private TerminalSandboxRuntime runtime;
    private TerminalSandboxTaskHandler handler;

    @BeforeEach
    void setUp() {
        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getTerminal().setEnabled(true);
        props.getTerminal().setPullPolicy("never");
        props.getTerminal().setImage("alpine:3.17");
        props.getTerminal().setTimeoutMs(8_000L);
        props.getTerminal().setMaxMemoryMb(64);
        props.getTerminal().setMaxCpuCores(0.25);
        props.getTerminal().setMaxPids(16);

        runtime = new TerminalSandboxRuntime(props, new DefaultProcessCommandExecutor());
        handler = new TerminalSandboxTaskHandler(new RuntimeResolver(new RuntimeRegistry(List.of(runtime))));
    }

    @Test
    void approvedCommandsExecuteInsideIsolatedContainerWorkdir() {
        TaskHandlerResult echoRes = handler.execute(TaskHandlerContext.builder()
                .userId(1L).workflowId(301L).executionId("exec-tm-1").taskKey("tm_echo").taskType("TERMINAL_SANDBOX")
                .executionInput(Map.of("orgRefId", 10L, "missionId", "m-tm-1"))
                .config(Map.of(
                        "command", "echo hello-orynx",
                        "workingDir", "/tmp/work",
                        "emitArtifact", true,
                        "artifactName", "term-out.txt"
                ))
                .build());
        assertTrue(echoRes.isSuccess(), () -> "Expected success, got: " + echoRes.getErrorMessage());
        assertTrue(String.valueOf(echoRes.getOutput().get("stdout")).trim().equals("hello-orynx"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> arts = (List<Map<String, Object>>) echoRes.getOutput().get("emittedArtifacts");
        assertThat(arts).hasSize(1);
        assertEquals("term-out.txt", arts.get(0).get("fileName"));

        RuntimeExecutionResult pwdRes = runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec",
                Map.of("command", "pwd", "workingDir", "/tmp/work"), null, null));
        assertTrue(pwdRes.success());
        assertEquals("/tmp/work", pwdRes.stdout().trim());

        RuntimeExecutionResult lsRes = runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec",
                Map.of("command", "ls /tmp/work", "workingDir", "/tmp/work"), null, null));
        assertTrue(lsRes.success());
    }

    @Test
    void prohibitedCommandsInjectionTraversalAndUnauthorizedAreBlocked() {
        RuntimeExecutionContext ctx = new RuntimeExecutionContext(
                1L, 10L, "m-tm-sec", 302L, "exec-tm-sec", "tm_sec", "corr-tm", () -> false);

        for (String bad : List.of(
                "wget http://1.1.1.1",
                "sh -c id",
                "env",
                "rm -rf /tmp/work",
                "echo a; id",
                "echo a && id",
                "cat ../../etc/passwd",
                "cat /etc/passwd"
        )) {
            RuntimeExecutionResult r = runtime.execute(new RuntimeExecutionRequest(
                    RuntimeType.TERMINAL, "exec", Map.of("command", bad), null, ctx));
            assertFalse(r.success(), () -> "Should have blocked command: " + bad);
            assertEquals(RuntimeFailureCategory.POLICY_DENIED, r.failureCategory());
        }

        // workingDir escape
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "ls", "workingDir", "/etc"), null, ctx)).failureCategory());

        // cross-org mismatch
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "echo hi", "orgRefId", 999L), null, ctx)).failureCategory());

        // disabled
        RuntimeProperties off = new RuntimeProperties();
        TerminalSandboxRuntime disabledTm = new TerminalSandboxRuntime(off, new DefaultProcessCommandExecutor());
        assertEquals(RuntimeFailureCategory.RUNTIME_DISABLED, disabledTm.execute(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "echo hi"), null, ctx)).failureCategory());
    }
}
