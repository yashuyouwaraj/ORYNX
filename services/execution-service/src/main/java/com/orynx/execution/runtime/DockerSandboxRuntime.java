package com.orynx.execution.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hardened Docker sandbox runtime.
 * Enforces exact/digest-pinned image allowlist, blocks privileged mode, host Docker socket,
 * host namespaces, arbitrary volume mounts, extra capabilities, and excessive resources.
 * Defaults to DISABLED (orynx.execution.runtime.docker.enabled=false).
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class DockerSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "docker-sandbox";
    private final RuntimeProperties properties;
    private final ProcessCommandExecutor commandExecutor;
    private final AtomicReference<String> lastHealthStatus = new AtomicReference<>("DISABLED");
    private final AtomicReference<String> lastFailureCategory = new AtomicReference<>(null);

    public DockerSandboxRuntime(RuntimeProperties properties) {
        this(properties, new DefaultProcessCommandExecutor());
    }

    @Autowired
    public DockerSandboxRuntime(RuntimeProperties properties, ProcessCommandExecutor commandExecutor) {
        this.properties = properties != null ? properties : new RuntimeProperties();
        this.commandExecutor = commandExecutor != null ? commandExecutor : new DefaultProcessCommandExecutor();
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.DockerProperties d = properties.getDocker();
        boolean active = properties.isEnabled() && d.isEnabled();
        String health = active ? (lastHealthStatus.get().equals("DISABLED") ? "HEALTHY" : lastHealthStatus.get()) : "DISABLED";
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.DOCKER,
                "1.0",
                active ? RuntimeStatus.AVAILABLE : RuntimeStatus.CONTRACT_ONLY,
                active,
                d.isIsolationVerified(),
                Set.of(RuntimeCapability.CONTAINER_ISOLATION, RuntimeCapability.ARTIFACT_EMISSION),
                "Hardened zero-network container runtime (no host socket, privileged=false, allowlisted/digest images)",
                d.getTimeoutMs(),
                d.getMaxMemoryMb(),
                true,
                health,
                lastFailureCategory.get()
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.DOCKER;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = DockerCliSupport.buildAudit(RUNTIME_ID, RuntimeType.DOCKER, request);
        RuntimeProperties.DockerProperties d = properties.getDocker();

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

        if (!properties.isEnabled() || !d.isEnabled()) {
            return recordFailure(RuntimeFailureCategory.RUNTIME_DISABLED,
                    "Docker sandbox runtime is disabled by configuration",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        if (request.context() != null && request.context().isCancelled()) {
            return recordFailure(RuntimeFailureCategory.CANCELLED,
                    "Execution cancelled before container launch",
                    "", "", null, System.currentTimeMillis() - start, false, audit);
        }

        RuntimeExecutionPolicy basePolicy = new RuntimeExecutionPolicy(
                d.getTimeoutMs(),
                d.getMaxMemoryMb(),
                d.getMaxCpuCores(),
                d.getMaxPids(),
                d.getMaxOutputBytes(),
                false,
                Set.of(),
                Set.of(),
                RuntimeProperties.parseCsv(d.getAllowedImages(), false),
                true,
                16L * 1024L * 1024L
        );
        RuntimeExecutionPolicy effPolicy = basePolicy.tightenWith(request.policyOverrides());

        String image = String.valueOf(request.payload().get("image")).trim();
        List<String> containerArgs = extractCommandArgs(request.payload().get("command"));
        String containerName = "orynx-dk-" + UUID.randomUUID().toString().substring(0, 12);
        List<String> cmd = buildHardenedDockerCommand(d, effPolicy, containerName, image, containerArgs);
        List<String> cleanup = List.of(d.getDockerBinary(), "rm", "-f", containerName);
        audit.put("containerName", containerName);
        audit.put("image", image);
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
                    "Docker sandbox execution cancelled", stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }
        if (pr.timedOut()) {
            return recordFailure(RuntimeFailureCategory.TIMEOUT,
                    "Docker sandbox execution exceeded timeout of " + effPolicy.timeoutMs() + "ms",
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }
        if (pr.exitCode() == 137) {
            return recordFailure(RuntimeFailureCategory.RESOURCE_LIMIT,
                    "Docker sandbox terminated by memory/resource limit (SIGKILL)",
                    stdout, stderr, 137, durationMs, false, audit);
        }
        if (pr.exitCode() != 0) {
            return recordFailure(RuntimeFailureCategory.EXECUTION_ERROR,
                    "Docker sandbox exited with non-zero code " + pr.exitCode(),
                    stdout, stderr, pr.exitCode(), durationMs, false, audit);
        }

        lastHealthStatus.set("HEALTHY");
        lastFailureCategory.set(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stdout", stdout);
        out.put("stderr", stderr);
        out.put("exitCode", pr.exitCode());
        out.put("image", image);
        out.put("runtimeId", RUNTIME_ID);
        out.put("durationMs", durationMs);
        if (Boolean.TRUE.equals(request.payload().get("emitArtifact"))) {
            String artName = request.payload().get("artifactName") instanceof String s && !s.isBlank()
                    ? s : "docker-output.txt";
            out.put("emittedArtifacts", List.of(
                    DockerCliSupport.buildEmittedArtifact(artName, "text/plain", stdout, request.context())
            ));
        }
        return RuntimeExecutionResult.ok(out, stdout, stderr, pr.exitCode(), durationMs, audit);
    }

    List<String> buildHardenedDockerCommand(
            RuntimeProperties.DockerProperties d,
            RuntimeExecutionPolicy effPolicy,
            String containerName,
            String image,
            List<String> containerArgs
    ) {
        String mem = effPolicy.maxMemoryMb() + "m";
        List<String> cmd = new ArrayList<>();
        cmd.add(d.getDockerBinary());
        cmd.add("run");
        cmd.add("--rm");
        if (d.getPullPolicy() != null && !d.getPullPolicy().isBlank()) {
            cmd.add("--pull=" + d.getPullPolicy().trim());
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
        cmd.add("/tmp:rw,noexec,nosuid,size=16m");
        cmd.add(image);
        cmd.addAll(containerArgs);
        return cmd;
    }

    public String validatePolicy(RuntimeExecutionRequest request) {
        if (request == null) {
            return "Request must not be null";
        }
        Map<String, Object> p = request.payload();
        if (Boolean.TRUE.equals(p.get("privileged"))) {
            return "Privileged containers are prohibited";
        }
        if (Boolean.TRUE.equals(p.get("mountDockerSocket"))) {
            return "Host Docker socket mounting is prohibited";
        }
        Object networkMode = p.get("networkMode");
        if (networkMode instanceof String nm && !nm.isBlank() && !"none".equalsIgnoreCase(nm.trim())) {
            return "Host or unrestricted container network namespaces are prohibited";
        }
        if (Boolean.TRUE.equals(p.get("hostPid")) || Boolean.TRUE.equals(p.get("hostIpc"))
                || Boolean.TRUE.equals(p.get("hostNetwork"))) {
            return "Host PID/IPC/network namespaces are prohibited";
        }
        for (String mountKey : List.of("volumes", "mounts", "binds", "devices", "capAdd")) {
            Object v = p.get(mountKey);
            if (v instanceof Collection<?> col && !col.isEmpty()) {
                return "Unsafe container option '" + mountKey + "' is prohibited";
            }
        }
        RuntimeProperties.DockerProperties d = properties.getDocker();
        Object reqMem = p.get("memoryMb");
        if (reqMem instanceof Number n && n.intValue() > d.getMaxMemoryMb()) {
            return "Requested memoryMb exceeds configured limit of " + d.getMaxMemoryMb();
        }
        Object reqCpu = p.get("cpuCores");
        if (reqCpu instanceof Number n && n.doubleValue() > d.getMaxCpuCores()) {
            return "Requested cpuCores exceeds configured limit of " + d.getMaxCpuCores();
        }
        Object reqPids = p.get("pidsLimit");
        if (reqPids instanceof Number n && n.intValue() > d.getMaxPids()) {
            return "Requested pidsLimit exceeds configured limit of " + d.getMaxPids();
        }
        Object imageObj = p.get("image");
        if (!(imageObj instanceof String image) || image.isBlank()) {
            return "Container image is required";
        }
        Set<String> allowed = RuntimeProperties.parseCsv(d.getAllowedImages(), false);
        if (!DockerCliSupport.matchesImageAllowlist(image, allowed)) {
            return "Container image is not in the configured allowlist";
        }
        Object rawCmd = p.get("command");
        if (rawCmd != null) {
            if (!(rawCmd instanceof Collection<?> col)) {
                return "payload.command must be an array of strings";
            }
            for (Object item : col) {
                if (!(item instanceof String s) || s.isEmpty()) {
                    return "payload.command entries must be non-empty strings";
                }
            }
        }
        return null;
    }

    private static List<String> extractCommandArgs(Object rawCmd) {
        if (!(rawCmd instanceof Collection<?> col)) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        for (Object item : col) {
            if (item instanceof String s && !s.isEmpty()) {
                args.add(s);
            }
        }
        return args;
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
