package com.orynx.execution.runtime;

import java.util.Collections;
import java.util.Set;

public record RuntimeExecutionPolicy(
        long timeoutMs,
        int maxMemoryMb,
        double maxCpuCores,
        int maxPids,
        int maxOutputBytes,
        boolean networkEnabled,
        Set<String> allowedHosts,
        Set<String> allowedCommands,
        Set<String> allowedImages,
        boolean requireHitlForSensitiveActions,
        long workspaceMaxBytes
) {
    public static RuntimeExecutionPolicy defaults() {
        return new RuntimeExecutionPolicy(
                15_000L, 256, 0.5, 32, 65_536, false,
                Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                true, 32L * 1024L * 1024L
        );
    }

    /**
     * Merges a caller-supplied override so it can only TIGHTEN server bounds, never weaken them.
     */
    public RuntimeExecutionPolicy tightenWith(RuntimeExecutionPolicy override) {
        if (override == null) {
            return this;
        }
        long effTimeout = override.timeoutMs > 0 ? Math.min(this.timeoutMs, override.timeoutMs) : this.timeoutMs;
        int effMem = override.maxMemoryMb > 0 ? Math.min(this.maxMemoryMb, override.maxMemoryMb) : this.maxMemoryMb;
        double effCpu = override.maxCpuCores > 0 ? Math.min(this.maxCpuCores, override.maxCpuCores) : this.maxCpuCores;
        int effPids = override.maxPids > 0 ? Math.min(this.maxPids, override.maxPids) : this.maxPids;
        int effOut = override.maxOutputBytes > 0 ? Math.min(this.maxOutputBytes, override.maxOutputBytes) : this.maxOutputBytes;
        long effWorkspace = override.workspaceMaxBytes > 0
                ? Math.min(this.workspaceMaxBytes, override.workspaceMaxBytes) : this.workspaceMaxBytes;
        boolean effNet = this.networkEnabled && override.networkEnabled;
        boolean effHitl = this.requireHitlForSensitiveActions || override.requireHitlForSensitiveActions;
        return new RuntimeExecutionPolicy(
                effTimeout, effMem, effCpu, effPids, effOut, effNet,
                this.allowedHosts, this.allowedCommands, this.allowedImages, effHitl, effWorkspace
        );
    }
}
