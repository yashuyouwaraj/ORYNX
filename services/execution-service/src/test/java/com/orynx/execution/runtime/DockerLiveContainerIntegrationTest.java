package com.orynx.execution.runtime;

import com.orynx.execution.handler.DockerSandboxTaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Live hardened container verification for DockerSandboxRuntime using cached alpine:3.17 (--pull=never).
 */
class DockerLiveContainerIntegrationTest {

    private DockerSandboxRuntime runtime;
    private DockerSandboxTaskHandler handler;

    @BeforeEach
    void setUp() {
        RuntimeProperties props = new RuntimeProperties();
        props.setEnabled(true);
        props.getDocker().setEnabled(true);
        props.getDocker().setPullPolicy("never");
        props.getDocker().setAllowedImages("alpine:3.17");
        props.getDocker().setTimeoutMs(8_000L);
        props.getDocker().setMaxMemoryMb(64);
        props.getDocker().setMaxCpuCores(0.5);
        props.getDocker().setMaxPids(16);

        runtime = new DockerSandboxRuntime(props, new DefaultProcessCommandExecutor());
        handler = new DockerSandboxTaskHandler(new RuntimeResolver(new RuntimeRegistry(List.of(runtime))));
    }

    @Test
    void positiveHardenedAlpineExecutionConfirmsNonRootReadOnlyAndArtifactEmission() {
        TaskHandlerResult idRes = handler.execute(TaskHandlerContext.builder()
                .userId(1L).workflowId(201L).executionId("exec-dk-1").taskKey("dk_id").taskType("DOCKER_SANDBOX")
                .executionInput(Map.of("orgRefId", 10L, "missionId", "m-dk-1"))
                .config(Map.of(
                        "image", "alpine:3.17",
                        "command", List.of("id"),
                        "emitArtifact", true,
                        "artifactName", "docker-id.txt"
                ))
                .build());
        assertTrue(idRes.isSuccess(), () -> "Expected success, got error: " + idRes.getErrorMessage());
        assertTrue(String.valueOf(idRes.getOutput().get("stdout")).contains("uid=10001"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> arts = (List<Map<String, Object>>) idRes.getOutput().get("emittedArtifacts");
        assertThat(arts).hasSize(1);
        assertEquals("docker-id.txt", arts.get(0).get("fileName"));

        // Read-only rootfs must reject write to /root-write-fail
        RuntimeExecutionResult roRes = runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run",
                Map.of("image", "alpine:3.17", "command", List.of("touch", "/root-write-fail")),
                null, null));
        assertFalse(roRes.success());
        assertEquals(RuntimeFailureCategory.EXECUTION_ERROR, roRes.failureCategory());

        // Network disabled (--network=none) must fail outbound wget
        RuntimeExecutionResult netRes = runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run",
                Map.of("image", "alpine:3.17", "command", List.of("wget", "-T", "2", "-qO-", "http://1.1.1.1")),
                null, null));
        assertFalse(netRes.success());
    }

    @Test
    void negativeDockerRequestsAreRejectedAndTimeoutCleansUp() {
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "alpine:3.17", "privileged", true), null, null)).failureCategory());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "alpine:3.17", "mountDockerSocket", true), null, null)).failureCategory());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "alpine:3.17", "volumes", List.of("/:/host")), null, null)).failureCategory());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "ubuntu:latest"), null, null)).failureCategory());
        assertEquals(RuntimeFailureCategory.POLICY_DENIED, runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run", Map.of("image", "alpine:3.17", "memoryMb", 4096), null, null)).failureCategory());

        RuntimeExecutionResult toRes = runtime.execute(new RuntimeExecutionRequest(
                RuntimeType.DOCKER, "run",
                Map.of("image", "alpine:3.17", "command", List.of("sleep", "30")),
                new RuntimeExecutionPolicy(1_500L, 64, 0.5, 16, 16_384, false,
                        java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), true, 0L),
                null));
        assertFalse(toRes.success());
        assertEquals(RuntimeFailureCategory.TIMEOUT, toRes.failureCategory());
    }
}
