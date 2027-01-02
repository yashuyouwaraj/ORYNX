package com.orynx.execution.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Reference Python 3.12 sandbox runtime.
 * Runs exclusively inside a hardened, non-root, zero-network, read-only Docker container
 * with strict CPU, memory, PID, output, and timeout limits and NO host env/socket mounts.
 * Defaults to DISABLED (orynx.execution.runtime.python.enabled=false).
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
@Slf4j
public class PythonSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "python-sandbox-3.12";
    private static final int MAX_CODE_CHARS = 65_536;
    private static final int MAX_INPUT_JSON_CHARS = 131_072;
    private static final Pattern PRECHECK_FORBIDDEN = Pattern.compile(
            "(?i)(docker\\.sock|/var/run/docker|/etc/passwd|/etc/shadow|\\bsubprocess\\b|\\bctypes\\b|\\b__import__\\b)"
    );
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RuntimeProperties properties;
    private final ProcessCommandExecutor commandExecutor;
    private final AtomicReference<String> lastHealthStatus = new AtomicReference<>("DISABLED");
    private final AtomicReference<String> lastFailureCategory = new AtomicReference<>(null);

    @Autowired
    public PythonSandboxRuntime(RuntimeProperties properties, ProcessCommandExecutor commandExecutor) {
        this.properties = properties != null ? properties : new RuntimeProperties();
        this.commandExecutor = commandExecutor;
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.PythonProperties py = properties.getPython();
        boolean active = properties.isEnabled() && py.isEnabled();
        String health = active ? (lastHealthStatus.get().equals("DISABLED") ? "HEALTHY" : lastHealthStatus.get()) : "DISABLED";
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.PYTHON,
                "3.12",
                active ? RuntimeStatus.AVAILABLE : RuntimeStatus.DISABLED,
                active,
                py.isIsolationVerified(),
                Set.of(RuntimeCapability.CODE_EXECUTION, RuntimeCapability.ARTIFACT_EMISSION),
                "Hardened zero-network Python 3.12 container sandbox (default disabled)",
                py.getTimeoutMs(),
                py.getMaxMemoryMb(),
                true,
                health,
                lastFailureCategory.get()
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        if (request == null || request.runtimeType() != RuntimeType.PYTHON) {
            return false;
        }
        return request.action().isEmpty() || "execute".equalsIgnoreCase(request.action());
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        RuntimeProperties.PythonProperties py = properties.getPython();
        Map<String, Object> audit = buildAudit(request);

        if (!properties.isEnabled() || !py.isEnabled()) {
            return recordFailure(RuntimeFailureCategory.RUNTIME_DISABLED,
                    "Python sandbox runtime is disabled by configuration",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        if (DockerCliSupport.hasOrgMismatch(request)) {
            return recordFailure(RuntimeFailureCategory.POLICY_DENIED,
                    "Organization mismatch between request payload and authenticated context",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        if (request.context() != null && request.context().isCancelled()) {
            return recordFailure(RuntimeFailureCategory.CANCELLED,
                    "Execution cancelled before sandbox launch",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        Object rawCode = request.payload().get("code");
        if (!(rawCode instanceof String code) || code.isBlank()) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.INVALID_INPUT,
                    "payload.code must be a non-empty string",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }
        if (code.length() > MAX_CODE_CHARS) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.RESOURCE_LIMIT,
                    "payload.code exceeds maximum size of " + MAX_CODE_CHARS + " chars",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }
        if (PRECHECK_FORBIDDEN.matcher(code).find()) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.POLICY_DENIED,
                    "Code rejected by pre-execution security policy",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }

        RuntimeExecutionPolicy basePolicy = new RuntimeExecutionPolicy(
                py.getTimeoutMs(),
                py.getMaxMemoryMb(),
                py.getMaxCpuCores(),
                py.getMaxPids(),
                py.getMaxOutputBytes(),
                py.isNetworkEnabled(),
                Set.of(),
                Set.of(),
                Set.of(py.getImage()),
                true,
                32L * 1024L * 1024L
        );
        RuntimeExecutionPolicy effPolicy = basePolicy.tightenWith(request.policyOverrides());

        Object inputObj = request.payload().getOrDefault("input", Map.of());
        String stdinJson;
        try {
            Map<String, Object> runnerReq = new LinkedHashMap<>();
            runnerReq.put("code", code);
            runnerReq.put("input", inputObj instanceof Map<?, ?> ? inputObj : Map.of("value", inputObj));
            runnerReq.put("allowed_imports", new ArrayList<>(RuntimeProperties.parseCsv(py.getAllowedImports(), true)));
            runnerReq.put("timeout_seconds", Math.max(0.5, effPolicy.timeoutMs() / 1000.0));
            runnerReq.put("max_memory_mb", effPolicy.maxMemoryMb());
            stdinJson = MAPPER.writeValueAsString(runnerReq);
        } catch (Exception ex) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.INVALID_INPUT,
                    "Failed to serialize sandbox payload",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }
        if (stdinJson.length() > MAX_INPUT_JSON_CHARS) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.RESOURCE_LIMIT,
                    "Sandbox payload exceeds maximum size of " + MAX_INPUT_JSON_CHARS + " chars",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }

        String containerName = "orynx-py-" + UUID.randomUUID().toString().substring(0, 12);
        List<String> cmd = buildHardenedDockerCommand(py, effPolicy, containerName);
        List<String> cleanup = List.of(py.getDockerBinary(), "rm", "-f", containerName);
        audit.put("containerName", containerName);
        audit.put("networkMode", effPolicy.networkEnabled() ? "restricted" : "none");

        ProcessCommandExecutor.ProcessResult pr = commandExecutor.execute(
                cmd,
                stdinJson,
                DockerCliSupport.minimalDockerCliEnv(), // Host CLI lookup only; container gets zero host env vars
                effPolicy.timeoutMs(),
                effPolicy.maxOutputBytes(),
                request.context() != null ? request.context()::isCancelled : null,
                cleanup
        );

        long durationMs = System.currentTimeMillis() - start;
        if (pr.cancelled()) {
            return recordFailure(RuntimeFailureCategory.CANCELLED,
                    "Python sandbox execution cancelled",
                    pr.stdout(), pr.stderr(), pr.exitCode(), durationMs, false, audit);
        }
        if (pr.timedOut()) {
            return recordFailure(RuntimeFailureCategory.TIMEOUT,
                    "Python sandbox execution exceeded timeout of " + effPolicy.timeoutMs() + "ms",
                    pr.stdout(), pr.stderr(), pr.exitCode(), durationMs, true, audit);
        }

        return parseRunnerOutput(pr, effPolicy, request, durationMs, audit);
    }

    List<String> buildHardenedDockerCommand(
            RuntimeProperties.PythonProperties py,
            RuntimeExecutionPolicy effPolicy,
            String containerName
    ) {
        String mem = effPolicy.maxMemoryMb() + "m";
        List<String> cmd = new ArrayList<>();
        cmd.add(py.getDockerBinary());
        cmd.add("run");
        cmd.add("--rm");
        if (py.getPullPolicy() != null && !py.getPullPolicy().isBlank()) {
            cmd.add("--pull=" + py.getPullPolicy().trim());
        }
        cmd.add("-i");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("--read-only");
        cmd.add("--cap-drop=ALL");
        cmd.add("--security-opt=no-new-privileges:true");
        cmd.add("--user");
        cmd.add("10001:10001");
        cmd.add("--network=none");
        cmd.add("--cpus=" + effPolicy.maxCpuCores());
        cmd.add("--memory=" + mem);
        cmd.add("--memory-swap=" + mem);
        cmd.add("--pids-limit=" + effPolicy.maxPids());
        cmd.add("--tmpfs");
        cmd.add("/tmp:rw,noexec,nosuid,size=32m");
        cmd.add("-e");
        cmd.add("PYTHONDONTWRITEBYTECODE=1");
        if (py.getRunnerMountPath() != null && !py.getRunnerMountPath().isBlank()) {
            cmd.add("-v");
            cmd.add(py.getRunnerMountPath().trim() + ":/app/runner.py:ro");
            cmd.add("--entrypoint");
            cmd.add("python3");
            cmd.add(py.getImage());
            cmd.add("-I");
            cmd.add("/app/runner.py");
        } else {
            cmd.add(py.getImage());
        }
        return cmd;
    }

    private RuntimeExecutionResult parseRunnerOutput(
            ProcessCommandExecutor.ProcessResult pr,
            RuntimeExecutionPolicy effPolicy,
            RuntimeExecutionRequest request,
            long durationMs,
            Map<String, Object> audit
    ) {
        String stdout = RuntimeSecretRedactor.truncateAndRedact(pr.stdout(), effPolicy.maxOutputBytes());
        String stderr = RuntimeSecretRedactor.truncateAndRedact(pr.stderr(), effPolicy.maxOutputBytes());

        if (pr.exitCode() == 137) {
            return recordFailure(RuntimeFailureCategory.RESOURCE_LIMIT,
                    "Python sandbox terminated by memory/resource limit (SIGKILL)",
                    stdout, stderr, 137, durationMs, false, audit);
        }

        if (stdout.isBlank()) {
            return recordFailure(RuntimeFailureCategory.ISOLATION_ERROR,
                    "Python sandbox returned empty output (exitCode=" + pr.exitCode() + ")",
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }

        try {
            Map<String, Object> parsed = MAPPER.readValue(stdout, new TypeReference<>() {});
            boolean ok = Boolean.TRUE.equals(parsed.get("ok"));
            String rStdout = RuntimeSecretRedactor.truncateAndRedact(
                    String.valueOf(parsed.getOrDefault("stdout", "")), effPolicy.maxOutputBytes());
            String rStderr = RuntimeSecretRedactor.truncateAndRedact(
                    String.valueOf(parsed.getOrDefault("stderr", "")), effPolicy.maxOutputBytes());
            if (ok) {
                lastHealthStatus.set("HEALTHY");
                lastFailureCategory.set(null);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("result", parsed.get("result"));
                out.put("stdout", rStdout);
                out.put("stderr", rStderr);
                out.put("runtimeId", RUNTIME_ID);
                out.put("durationMs", durationMs);
                if (Boolean.TRUE.equals(request.payload().get("emitArtifact"))) {
                    String artName = request.payload().get("artifactName") instanceof String s && !s.isBlank()
                            ? s : "python-result.json";
                    String jsonText = MAPPER.writeValueAsString(parsed.get("result"));
                    out.put("emittedArtifacts", List.of(
                            DockerCliSupport.buildEmittedArtifact(artName, "application/json", jsonText, request.context())
                    ));
                }
                return RuntimeExecutionResult.ok(out, rStdout, rStderr, pr.exitCode(), durationMs, audit);
            }
            RuntimeFailureCategory cat = parseCategory(String.valueOf(parsed.getOrDefault("failure_category", "EXECUTION_ERROR")));
            String err = String.valueOf(parsed.getOrDefault("error", "Python sandbox execution failed"));
            boolean retryable = cat == RuntimeFailureCategory.TIMEOUT;
            return recordFailure(cat, err, rStdout, rStderr, pr.exitCode(), durationMs, retryable, audit);
        } catch (Exception ex) {
            return recordFailure(RuntimeFailureCategory.EXECUTION_ERROR,
                    "Failed to parse sandbox response JSON",
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }
    }

    private RuntimeExecutionResult recordFailure(
            RuntimeFailureCategory cat, String err, String stdout, String stderr,
            Integer exitCode, long durationMs, boolean retryable, Map<String, Object> audit
    ) {
        if (cat != RuntimeFailureCategory.RUNTIME_DISABLED && cat != RuntimeFailureCategory.CANCELLED) {
            lastHealthStatus.set("DEGRADED");
            lastFailureCategory.set(cat.name());
        }
        return RuntimeExecutionResult.failed(cat, err, stdout, stderr, exitCode, durationMs, retryable, audit);
    }

    private static RuntimeFailureCategory parseCategory(String raw) {
        try {
            return RuntimeFailureCategory.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
            return RuntimeFailureCategory.EXECUTION_ERROR;
        }
    }

    private static Map<String, Object> buildAudit(RuntimeExecutionRequest req) {
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("runtimeId", RUNTIME_ID);
        audit.put("runtimeType", RuntimeType.PYTHON.name());
        if (req.context() != null) {
            if (req.context().userId() != null) audit.put("userId", req.context().userId());
            if (req.context().orgRefId() != null) audit.put("orgRefId", req.context().orgRefId());
            if (req.context().missionId() != null) audit.put("missionId", req.context().missionId());
            if (req.context().workflowId() != null) audit.put("workflowId", req.context().workflowId());
            if (req.context().executionId() != null) audit.put("executionId", req.context().executionId());
            if (req.context().correlationId() != null) audit.put("correlationId", req.context().correlationId());
        }
        return audit;
    }
}
