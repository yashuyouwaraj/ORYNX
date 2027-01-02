package com.orynx.execution.runtime;

import java.util.Set;

public record RuntimeDescriptor(
        String runtimeId,
        RuntimeType runtimeType,
        String version,
        RuntimeStatus status,
        boolean enabled,
        boolean isolationVerified,
        Set<RuntimeCapability> capabilities,
        String description,
        long maxTimeoutMs,
        int maxMemoryMb,
        boolean networkDefaultDisabled,
        String lastHealthStatus,
        String lastFailureCategory
) {
    public RuntimeDescriptor(
            String runtimeId,
            RuntimeType runtimeType,
            String version,
            RuntimeStatus status,
            boolean enabled,
            boolean isolationVerified,
            Set<RuntimeCapability> capabilities,
            String description,
            long maxTimeoutMs,
            int maxMemoryMb,
            boolean networkDefaultDisabled
    ) {
        this(runtimeId, runtimeType, version, status, enabled, isolationVerified, capabilities,
                description, maxTimeoutMs, maxMemoryMb, networkDefaultDisabled,
                status != null ? status.name() : "UNKNOWN", null);
    }
}
