package com.orynx.execution.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Docker sandbox runtime contract.
 * Enforces image allowlist, blocks privileged mode, host Docker socket, host namespaces,
 * and arbitrary host volume mounts. Remains CONTRACT_ONLY until isolated runner is verified.
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class DockerSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "docker-sandbox-contract";
    private final RuntimeProperties properties;

    @Autowired
    public DockerSandboxRuntime(RuntimeProperties properties) {
        this.properties = properties != null ? properties : new RuntimeProperties();
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.DockerProperties d = properties.getDocker();
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.DOCKER,
                "1.0-contract",
                RuntimeStatus.CONTRACT_ONLY,
                false,
                false,
                Set.of(RuntimeCapability.CONTAINER_ISOLATION, RuntimeCapability.ARTIFACT_EMISSION),
                "Isolated container runtime contract (no host socket, privileged=false, allowlisted images only)",
                d.getTimeoutMs(),
                d.getMaxMemoryMb(),
                true
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.DOCKER;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = Map.of("runtimeId", RUNTIME_ID, "runtimeType", RuntimeType.DOCKER.name());
        String violation = validatePolicy(request);
        if (violation != null) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.POLICY_DENIED, violation, "", "", null,
                    System.currentTimeMillis() - start, false, audit
            );
        }
        return RuntimeExecutionResult.failed(
                RuntimeFailureCategory.RUNTIME_DISABLED,
                "Docker runtime is CONTRACT_ONLY until isolated runner environment is verified",
                "", "", null, System.currentTimeMillis() - start, false, audit
        );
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
        if (networkMode instanceof String nm && "host".equalsIgnoreCase(nm.trim())) {
            return "Host network namespace is prohibited";
        }
        if (Boolean.TRUE.equals(p.get("hostPid")) || Boolean.TRUE.equals(p.get("hostIpc"))) {
            return "Host PID/IPC namespaces are prohibited";
        }
        Object mounts = p.get("volumes");
        if (mounts instanceof Collection<?> col && !col.isEmpty()) {
            return "Arbitrary host volume mounts are prohibited";
        }
        Object imageObj = p.get("image");
        if (!(imageObj instanceof String image) || image.isBlank()) {
            return "Container image is required";
        }
        Set<String> allowed = RuntimeProperties.parseCsv(properties.getDocker().getAllowedImages(), false);
        if (allowed.isEmpty() || !allowed.contains(image.trim())) {
            return "Container image is not in the configured allowlist";
        }
        return null;
    }
}
