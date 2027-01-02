package com.orynx.execution.runtime;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RuntimeRegistry {

    private final Map<String, ExecutionRuntime> byId = new ConcurrentHashMap<>();
    private final Map<RuntimeType, ExecutionRuntime> byType = new ConcurrentHashMap<>();

    public RuntimeRegistry(List<ExecutionRuntime> runtimes) {
        if (runtimes != null) {
            for (ExecutionRuntime runtime : runtimes) {
                if (runtime == null || runtime.descriptor() == null) {
                    continue;
                }
                RuntimeDescriptor d = runtime.descriptor();
                if (d.runtimeId() == null || d.runtimeId().isBlank()) {
                    throw new IllegalArgumentException("ExecutionRuntime must declare a non-blank runtimeId");
                }
                ExecutionRuntime prevId = byId.putIfAbsent(d.runtimeId(), runtime);
                if (prevId != null) {
                    throw new IllegalStateException("Duplicate ExecutionRuntime runtimeId: " + d.runtimeId());
                }
                if (d.runtimeType() != null) {
                    byType.putIfAbsent(d.runtimeType(), runtime);
                }
            }
        }
    }

    public List<RuntimeDescriptor> listDescriptors() {
        return byId.values().stream()
                .map(ExecutionRuntime::descriptor)
                .sorted(Comparator.comparing(RuntimeDescriptor::runtimeId))
                .toList();
    }

    public Optional<ExecutionRuntime> findById(String runtimeId) {
        return Optional.ofNullable(byId.get(runtimeId));
    }

    public Optional<ExecutionRuntime> findByType(RuntimeType type) {
        return Optional.ofNullable(byType.get(type));
    }

    public List<ExecutionRuntime> findByCapability(RuntimeCapability capability) {
        if (capability == null) {
            return List.of();
        }
        return byId.values().stream()
                .filter(r -> r.descriptor().capabilities() != null
                        && r.descriptor().capabilities().contains(capability))
                .sorted(Comparator.comparing(r -> r.descriptor().runtimeId()))
                .toList();
    }
}
