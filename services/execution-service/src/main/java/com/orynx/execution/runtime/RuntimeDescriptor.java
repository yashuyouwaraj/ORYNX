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
        boolean networkDefaultDisabled
) {}
