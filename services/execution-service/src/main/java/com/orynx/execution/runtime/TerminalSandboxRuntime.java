package com.orynx.execution.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Isolated container-backed terminal runtime.
 * Enforces strict command allowlist, blocks shells/metacharacters/path traversal,
 * and NEVER executes commands directly on the host OS.
 * Defaults to DISABLED (orynx.execution.runtime.terminal.enabled=false).
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class TerminalSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "terminal-sandbox";
    private static final Pattern SHELL_META = Pattern.compile("[;|&`$><\\r\\n(){}]");
    private static final Pattern PATH_TRAVERSAL = Pattern.compile("(^|[\\s/\\\\])\\.\\.([\\s/\\\\]|$)");
    private static final Pattern SENSITIVE_PATHS = Pattern.compile("(?i)(/etc/|/proc/|/sys/|docker\\.sock)");
    private static final Set<String> BANNED_SHELLS = Set.of("sh", "bash", "ash", "zsh", "dash", "cmd", "cmd.exe", "powershell", "pwsh");

    private final RuntimeProperties properties;
    private final ProcessCommandExecutor commandExecutor;
    private final AtomicReference<String> lastHealthStatus = new AtomicReference<>("DISABLED");
    private final AtomicReference<String> lastFailureCategory = new AtomicReference<>(null);

    public TerminalSandboxRuntime(RuntimeProperties properties) {
        this(properties, new DefaultProcessCommandExecutor());
    }

    @Autowired
    public TerminalSandboxRuntime(RuntimeProperties properties, ProcessCommandExecutor commandExecutor) {
        this.properties = properties != null ? properties : new RuntimeProperties();
        this.commandExecutor = commandExecutor != null ? commandExecutor : new DefaultProcessCommandExecutor();
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.TerminalProperties t = properties.getTerminal();
        boolean active = properties.isEnabled() && t.isEnabled();
        String health = active ? (lastHealthStatus.get().equals("DISABLED") ? "HEALTHY" : lastHealthStatus.get()) : "DISABLED";
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.TERMINAL,
                "1.0",
                active ? RuntimeStatus.AVAILABLE : RuntimeStatus.CONTRACT_ONLY,
                active,
                t.isIsolationVerified(),
                Set.of(RuntimeCapability.COMMAND_EXECUTION, RuntimeCapability.ARTIFACT_EMISSION),
                "Allowlisted zero-network container terminal runtime (never executes on host shell)",
                t.getTimeoutMs(),
                t.getMaxMemoryMb(),
                true,
                health,
                lastFailureCategory.get()
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.TERMINAL;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = DockerCliSupport.buildAudit(RUNTIME_ID, RuntimeType.TERMINAL, request);
        RuntimeProperties.TerminalProperties t = properties.getTerminal();

        if (DockerCliSupport.hasOrgMismatch(request)) {
            return recordFailure(RuntimeFailureCategory.POLICY_DENIED,
                    "Organization mismatch between request payload and authenticated context",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        String violation = validatePolicy(request);
        if (violation != null) {
            return recordFailure(RuntimeFailureCategory.POLICY_DENIED, violation, "", "", null,
                    System.currentTimeMillis() - start, false, audit);
        }

        if (!properties.isEnabled() || !t.isEnabled()) {
            return recordFailure(RuntimeFailureCategory.RUNTIME_DISABLED,
                    "Terminal sandbox runtime is disabled by configuration",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        if (request.context() != null && request.context().isCancelled()) {
            return recordFailure(RuntimeFailureCategory.CANCELLED,
                    "Execution cancelled before terminal launch",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        RuntimeExecutionPolicy basePolicy = new RuntimeExecutionPolicy(
                t.getTimeoutMs(),
                t.getMaxMemoryMb(),
                t.getMaxCpuCores(),
                t.getMaxPids(),
                t.getMaxOutputBytes(),
                false,
                Set.of(),
                Set.of(),
                Set.of(t.getImage()),
                true,
                16L * 1024L * 1024L
        );
        RuntimeExecutionPolicy effPolicy = basePolicy.tightenWith(request.policyOverrides());

        String[] argv = String.valueOf(request.payload().get("command")).trim().split("\\s+");
        String workDir = resolveWorkDir(request.payload().get("workingDir"));
        String containerName = "orynx-tm-" + UUID.randomUUID().toString().substring(0, 12);
        List<String> cmd = buildHardenedContainerCommand(t, effPolicy, containerName, workDir, argv);
        List<String> cleanup = List.of(t.getDockerBinary(), "rm", "-f", containerName);
        audit.put("containerName", containerName);
        audit.put("commandName", argv[0].toLowerCase(Locale.ROOT));
        audit.put("workingDir", workDir);
        audit.put("networkMode", "none");

        ProcessCommandExecutor.ProcessResult pr = commandExecutor.execute(
                cmd,
                null,
                DockerCliSupport.minimalDockerCliEnv(),
                effPolicy.timeoutMs(),
                effPolicy.maxOutputBytes(),
                request.context() != null ? request.context()::isCancelled : null,
                cleanup
        );

        long durationMs = System.currentTimeMillis() - start;
        String stdout = RuntimeSecretRedactor.truncateAndRedact(pr.stdout(), effPolicy.maxOutputBytes());
        String stderr = RuntimeSecretRedactor.truncateAndRedact(pr.stderr(), effPolicy.maxOutputBytes());

        if (pr.cancelled()) {
            return recordFailure(RuntimeFailureCategory.CANCELLED,
                    "Terminal sandbox execution cancelled", stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }
        if (pr.timedOut()) {
            return recordFailure(RuntimeFailureCategory.TIMEOUT,
                    "Terminal sandbox execution exceeded timeout of " + effPolicy.timeoutMs() + "ms",
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }
        if (pr.exitCode() != 0) {
            return recordFailure(RuntimeFailureCategory.EXECUTION_ERROR,
                    "Terminal command exited with non-zero code " + pr.exitCode(),
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }

        lastHealthStatus.set("HEALTHY");
        lastFailureCategory.set(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stdout", stdout);
        out.put("stderr", stderr);
        out.put("exitCode", pr.exitCode());
        out.put("workingDir", workDir);
        out.put("runtimeId", RUNTIME_ID);
        out.put("durationMs", durationMs);
        if (Boolean.TRUE.equals(request.payload().get("emitArtifact"))) {
            String artName = request.payload().get("artifactName") instanceof String s && !s.isBlank()
                    ? s : "terminal-output.txt";
            out.put("emittedArtifacts", List.of(
                    DockerCliSupport.buildEmittedArtifact(artName, "text/plain", stdout, request.context())
            ));
        }
        return RuntimeExecutionResult.ok(out, stdout, stderr, pr.exitCode(), durationMs, audit);
    }

    List<String> buildHardenedContainerCommand(
            RuntimeProperties.TerminalProperties t,
            RuntimeExecutionPolicy effPolicy,
            String containerName,
            String workDir,
            String[] argv
    ) {
        String mem = effPolicy.maxMemoryMb() + "m";
        List<String> cmd = new ArrayList<>();
        cmd.add(t.getDockerBinary());
        cmd.add("run");
        cmd.add("--rm");
        if (t.getPullPolicy() != null && !t.getPullPolicy().isBlank()) {
            cmd.add("--pull=" + t.getPullPolicy().trim());
        }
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
        cmd.add("/tmp/work:rw,noexec,nosuid,size=16m");
        cmd.add("--workdir");
        cmd.add(workDir);
        cmd.add(t.getImage());
        Collections.addAll(cmd, argv);
        return cmd;
    }

    public String validatePolicy(RuntimeExecutionRequest request) {
        if (request == null) {
            return "Request must not be null";
        }
        Object rawCmd = request.payload().get("command");
        if (!(rawCmd instanceof String cmd) || cmd.isBlank()) {
            return "payload.command must be a non-empty string";
        }
        String trimmed = cmd.trim();
        if (SHELL_META.matcher(trimmed).find()) {
            return "Shell metacharacters are prohibited in terminal commands";
        }
        if (PATH_TRAVERSAL.matcher(trimmed).find()) {
            return "Path traversal sequences are prohibited in terminal commands";
        }
        if (SENSITIVE_PATHS.matcher(trimmed).find()) {
            return "Access to sensitive host/system paths is prohibited";
        }
        Object workDir = request.payload().get("workingDir");
        if (workDir instanceof String wd && !wd.isBlank()) {
            String nwd = wd.trim().replace('\\', '/');
            if (!nwd.equals("/tmp/work") && !nwd.startsWith("/tmp/work/")) {
                return "workingDir must reside inside /tmp/work";
            }
            if (PATH_TRAVERSAL.matcher(nwd).find()) {
                return "Path traversal prohibited in workingDir";
            }
        }
        String[] parts = trimmed.split("\\s+");
        String base = parts[0].toLowerCase(Locale.ROOT);
        if (base.contains("/") || base.contains("\\")) {
            return "Absolute or relative executable paths are prohibited";
        }
        if (BANNED_SHELLS.contains(base)) {
            return "Direct shell invocation is prohibited";
        }
        Set<String> allowed = RuntimeProperties.parseCsv(properties.getTerminal().getAllowedCommands(), true);
        if (!allowed.contains(base)) {
            return "Command '" + base + "' is not in the configured allowlist";
        }
        return null;
    }

    private static String resolveWorkDir(Object raw) {
        if (raw instanceof String wd && !wd.isBlank()) {
            return wd.trim().replace('\\', '/');
        }
        return "/tmp/work";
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
}
