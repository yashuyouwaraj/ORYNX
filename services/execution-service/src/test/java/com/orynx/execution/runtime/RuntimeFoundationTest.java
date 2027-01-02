package com.orynx.execution.runtime;

import com.orynx.execution.handler.PythonRuntimeTaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.http.HttpExecutionProperties;
import com.orynx.execution.http.SsrfProtectionValidator;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeFoundationTest {

    private RuntimeProperties enabledPythonProps() {
        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getPython().setEnabled(true);
        props.getPython().setTimeoutMs(5000);
        props.getPython().setMaxMemoryMb(128);
        props.getPython().setMaxCpuCores(0.5);
        props.getPython().setMaxPids(16);
        return props;
    }

    @Test
    void registryAndResolverEnforceDisabledByDefault() {
        RuntimeProperties defaultProps = new RuntimeProperties();
        SsrfProtectionValidator ssrf = new SsrfProtectionValidator(new HttpExecutionProperties());
        PythonSandboxRuntime py = new PythonSandboxRuntime(defaultProps, (cmd, stdin, env, t, m, c, cl) -> null);
        BrowserSandboxRuntime br = new BrowserSandboxRuntime(defaultProps, ssrf);
        DockerSandboxRuntime dk = new DockerSandboxRuntime(defaultProps);
        TerminalSandboxRuntime tm = new TerminalSandboxRuntime(defaultProps);

        RuntimeRegistry registry = new RuntimeRegistry(List.of(py, br, dk, tm));
        assertEquals(4, registry.listDescriptors().size());
        assertFalse(py.descriptor().enabled());
        assertEquals(RuntimeStatus.CONTRACT_ONLY, br.descriptor().status());
        assertEquals(RuntimeStatus.CONTRACT_ONLY, dk.descriptor().status());
        assertEquals(RuntimeStatus.CONTRACT_ONLY, tm.descriptor().status());

        RuntimeResolver resolver = new RuntimeResolver(registry);
        RuntimeExecutionRequest req = new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "result = 1"), null, null);
        RuntimeResolver.ResolutionOutcome outcome = resolver.resolveForRequest(req);
        assertFalse(outcome.resolved());
        assertEquals(RuntimeFailureCategory.RUNTIME_DISABLED, outcome.failureCategory());
    }

    @Test
    void pythonHardenedDockerCommandHasNoHostSocketOrNetwork() {
        RuntimeProperties props = enabledPythonProps();
        PythonSandboxRuntime py = new PythonSandboxRuntime(props, (cmd, stdin, env, t, m, c, cl) -> null);
        List<String> cmd = py.buildHardenedDockerCommand(
                props.getPython(),
                RuntimeExecutionPolicy.defaults().tightenWith(null),
                "orynx-py-test"
        );
        assertTrue(cmd.contains("--read-only"));
        assertTrue(cmd.contains("--cap-drop=ALL"));
        assertTrue(cmd.contains("--security-opt=no-new-privileges:true"));
        assertTrue(cmd.contains("--network=none"));
        assertTrue(cmd.contains("10001:10001"));
        assertFalse(cmd.stream().anyMatch(s -> s.contains("docker.sock")));
        assertFalse(cmd.stream().anyMatch(s -> s.equals("--privileged")));
    }

    @Test
    void pythonExecutionParsesResultRedactsSecretsAndHandlesTimeoutCancel() {
        RuntimeProperties props = enabledPythonProps();
        List<String> capturedCmd = new ArrayList<>();
        Map<String, String> capturedEnv = new HashMap<>();

        ProcessCommandExecutor okExec = (cmd, stdin, env, timeout, maxOut, cancel, cleanup) -> {
            capturedCmd.addAll(cmd);
            capturedEnv.putAll(env);
            return new ProcessCommandExecutor.ProcessResult(
                    false, false, 0,
                    "{\"ok\":true,\"stdout\":\"Bearer eyJhbGciOiJIUzI1NiJ9.abcdef123456.xyz12345\",\"stderr\":\"\",\"result\":42}",
                    ""
            );
        };
        PythonSandboxRuntime py = new PythonSandboxRuntime(props, okExec);
        RuntimeExecutionResult ok = py.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "result = 40 + 2"), null,
                new RuntimeExecutionContext(1L, 10L, "m-1", 5L, "exec-1", "t1", "corr-1", () -> false)
        ));
        assertTrue(ok.success());
        assertEquals(42, ok.output().get("result"));
        assertFalse(ok.stdout().contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(capturedCmd.contains("PYTHONDONTWRITEBYTECODE=1"));
        assertTrue(capturedCmd.contains("--network=none"));
        assertFalse(capturedEnv.keySet().stream().anyMatch(k -> k.toUpperCase(Locale.ROOT).contains("SECRET")
                || k.toUpperCase(Locale.ROOT).contains("TOKEN")
                || k.toUpperCase(Locale.ROOT).contains("PASSWORD")));

        // Timeout
        PythonSandboxRuntime timeoutPy = new PythonSandboxRuntime(props, (c, s, e, t, m, ck, cl) ->
                new ProcessCommandExecutor.ProcessResult(true, false, -1, "", ""));
        RuntimeExecutionResult toRes = timeoutPy.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "while True: pass"), null, null));
        assertFalse(toRes.success());
        assertEquals(RuntimeFailureCategory.TIMEOUT, toRes.failureCategory());

        // Pre-launch cancel
        AtomicBoolean cancelled = new AtomicBoolean(true);
        RuntimeExecutionResult cRes = py.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "result = 1"), null,
                new RuntimeExecutionContext(1L, 10L, "m-1", 5L, "exec-1", "t1", "corr-1", cancelled::get)));
        assertFalse(cRes.success());
        assertEquals(RuntimeFailureCategory.CANCELLED, cRes.failureCategory());

        // Precheck forbidden pattern
        RuntimeExecutionResult pRes = py.execute(new RuntimeExecutionRequest(
                RuntimeType.PYTHON, "execute", Map.of("code", "import subprocess"), null, null));
        assertFalse(pRes.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, pRes.failureCategory());
    }

    @Test
    void browserPolicyBlocksSsrfMetadataDisallowedDomainAndRequiresHitl() {
        RuntimeProperties props = new RuntimeProperties();
        props.getBrowser().setAllowedDomains("example.com");
        SsrfProtectionValidator ssrf = new SsrfProtectionValidator(
                new HttpExecutionProperties(),
                host -> {
                    if ("public.example.com".equals(host) || "notallowed.org".equals(host)) {
                        return new InetAddress[]{InetAddress.getByAddress(new byte[]{93, (byte) 184, (byte) 216, 34})};
                    }
                    if ("evil.example.com".equals(host)) {
                        return new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})};
                    }
                    return new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})};
                }
        );
        BrowserSandboxRuntime br = new BrowserSandboxRuntime(props, ssrf);

        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "http://localhost:8080/admin"), null, null)));
        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "http://evil.example.com/latest/meta-data"), null, null)));
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "https://notallowed.org/"), null, null)));
        assertEquals(RuntimeFailureCategory.HITL_REQUIRED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "fill_payment", Map.of("url", "https://public.example.com/pay"), null, null)));
        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "http://postgres:5432/orynx"), null, null)));
        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "http://orchestrator-service/api/v1/missions"), null, null)));
        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "http://93.184.216.34/"), null, null)));
        assertEquals(RuntimeFailureCategory.SSRF_BLOCKED, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of(
                        "url", "https://public.example.com/start",
                        "redirectUrls", List.of("http://169.254.169.254/latest/meta-data/")), null, null)));
        assertEquals(RuntimeFailureCategory.RESOURCE_LIMIT, br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of(
                        "url", "https://public.example.com/start",
                        "redirectUrls", List.of("/r1", "/r2", "/r3", "/r4")), null, null)));
        assertNull(br.validatePolicy(
                new RuntimeExecutionRequest(RuntimeType.BROWSER, "navigate", Map.of("url", "https://public.example.com/docs"), null, null)));
    }

    @Test
    void dockerAndTerminalPoliciesBlockUnsafeExecution() {
        RuntimeProperties props = new RuntimeProperties();
        props.getDocker().setAllowedImages("python:3.12-slim");
        DockerSandboxRuntime dk = new DockerSandboxRuntime(props);
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "privileged", true), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "mountDockerSocket", true), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "networkMode", "host"), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "volumes", List.of("/:/host")), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "evil/image:latest"), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "memoryMb", 4096), null, null)));
        assertNotNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim", "capAdd", List.of("NET_ADMIN")), null, null)));
        assertNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "python:3.12-slim"), null, null)));

        // Digest-pinned image match
        props.getDocker().setAllowedImages("python");
        assertNull(dk.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run",
                Map.of("image", "python@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76"),
                null, null)));

        // Cross-org mismatch
        RuntimeProperties enabledDkProps = new RuntimeProperties();
        enabledDkProps.setEnabled(true);
        enabledDkProps.getDocker().setEnabled(true);
        enabledDkProps.getDocker().setAllowedImages("alpine:3.17");
        DockerSandboxRuntime dkCross = new DockerSandboxRuntime(enabledDkProps, (c, s, e, t, m, ck, cl) -> null);
        RuntimeExecutionResult crossRes = dkCross.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "alpine:3.17", "orgRefId", 999L), null,
                new RuntimeExecutionContext(1L, 10L, "m-1", 5L, "exec-1", "t1", "corr-1", () -> false)));
        assertFalse(crossRes.success());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, crossRes.failureCategory());

        TerminalSandboxRuntime tm = new TerminalSandboxRuntime(props);
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "ls; rm -rf /"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "cat ../../etc/passwd"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "cat /etc/passwd"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "sh -c id"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "/bin/sh -c id"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "curl https://evil.com"), null, null)));
        assertNotNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "ls", "workingDir", "/etc"), null, null)));
        assertNull(tm.validatePolicy(new RuntimeExecutionRequest(
                RuntimeType.TERMINAL, "exec", Map.of("command", "ls -la", "workingDir", "/tmp/work"), null, null)));
    }

    @Test
    void policyOverridesCanOnlyTightenBounds() {
        RuntimeExecutionPolicy base = new RuntimeExecutionPolicy(
                10_000, 256, 0.5, 32, 65_536, false, Set.of(), Set.of(), Set.of(), true, 10_000);
        RuntimeExecutionPolicy weakened = new RuntimeExecutionPolicy(
                999_999, 4096, 8.0, 500, 10_000_000, true, Set.of(), Set.of(), Set.of(), false, 999_999);
        RuntimeExecutionPolicy eff = base.tightenWith(weakened);
        assertEquals(10_000, eff.timeoutMs());
        assertEquals(256, eff.maxMemoryMb());
        assertEquals(0.5, eff.maxCpuCores());
        assertEquals(32, eff.maxPids());
        assertFalse(eff.networkEnabled());
        assertTrue(eff.requireHitlForSensitiveActions());
    }

    @Test
    void pythonTaskHandlerBridgesCleanlyIntoRegistry() {
        RuntimeProperties props = new RuntimeProperties();
        PythonSandboxRuntime py = new PythonSandboxRuntime(props, (c, s, e, t, m, ck, cl) -> null);
        RuntimeResolver resolver = new RuntimeResolver(new RuntimeRegistry(List.of(py)));
        PythonRuntimeTaskHandler handler = new PythonRuntimeTaskHandler(resolver);
        TaskHandlerRegistry hr = new TaskHandlerRegistry(List.of(handler));
        assertTrue(hr.supports("PYTHON_RUNTIME"));
        TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                .userId(1L).workflowId(2L).executionId("e1").taskKey("py1").taskType("PYTHON_RUNTIME")
                .config(Map.of("code", "result = 1")).build());
        assertFalse(res.isSuccess());
        assertFalse(res.isRetryable());
    }
}
