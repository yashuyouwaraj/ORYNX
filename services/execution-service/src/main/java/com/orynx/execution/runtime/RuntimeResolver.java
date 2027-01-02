package com.orynx.execution.runtime;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Resolves an eligible ExecutionRuntime for a request without silent fallback.
 */
@Component
@RequiredArgsConstructor
public class RuntimeResolver {

    public record ResolutionOutcome(
            boolean resolved,
            ExecutionRuntime runtime,
            RuntimeFailureCategory failureCategory,
            String reason
    ) {
        public static ResolutionOutcome ok(ExecutionRuntime runtime) {
            return new ResolutionOutcome(true, runtime, null, "Resolved " + runtime.descriptor().runtimeId());
        }

        public static ResolutionOutcome rejected(RuntimeFailureCategory category, String reason) {
            return new ResolutionOutcome(false, null, category, reason);
        }
    }

    private final RuntimeRegistry registry;

    public ResolutionOutcome resolveForRequest(RuntimeExecutionRequest request) {
        if (request == null || request.runtimeType() == null) {
            return ResolutionOutcome.rejected(RuntimeFailureCategory.INVALID_INPUT, "RuntimeType is required");
        }
        return registry.findByType(request.runtimeType())
                .map(runtime -> evaluateEligibility(runtime, request))
                .orElseGet(() -> ResolutionOutcome.rejected(
                        RuntimeFailureCategory.INVALID_INPUT,
                        "No runtime registered for type " + request.runtimeType()
                ));
    }

    public ResolutionOutcome resolveByCapabilities(Set<RuntimeCapability> requiredCapabilities) {
        if (requiredCapabilities == null || requiredCapabilities.isEmpty()) {
            return ResolutionOutcome.rejected(
                    RuntimeFailureCategory.INVALID_INPUT,
                    "At least one required capability must be specified"
            );
        }
        List<RuntimeDescriptor> descriptors = registry.listDescriptors();
        for (RuntimeDescriptor d : descriptors) {
            if (d.capabilities() != null && d.capabilities().containsAll(requiredCapabilities)) {
                ExecutionRuntime runtime = registry.findById(d.runtimeId()).orElse(null);
                if (runtime != null && d.enabled() && d.status() == RuntimeStatus.AVAILABLE) {
                    return ResolutionOutcome.ok(runtime);
                }
                if (runtime != null && !d.enabled()) {
                    return ResolutionOutcome.rejected(
                            RuntimeFailureCategory.RUNTIME_DISABLED,
                            "Matching runtime " + d.runtimeId() + " is disabled (" + d.status() + ")"
                    );
                }
            }
        }
        return ResolutionOutcome.rejected(
                RuntimeFailureCategory.POLICY_DENIED,
                "No registered runtime satisfies capabilities " + requiredCapabilities
        );
    }

    private ResolutionOutcome evaluateEligibility(ExecutionRuntime runtime, RuntimeExecutionRequest request) {
        RuntimeDescriptor d = runtime.descriptor();
        if (!d.enabled() || d.status() == RuntimeStatus.DISABLED || d.status() == RuntimeStatus.CONTRACT_ONLY) {
            return ResolutionOutcome.rejected(
                    RuntimeFailureCategory.RUNTIME_DISABLED,
                    "Runtime " + d.runtimeId() + " is not enabled (status=" + d.status() + ")"
            );
        }
        if (!runtime.supports(request)) {
            return ResolutionOutcome.rejected(
                    RuntimeFailureCategory.INVALID_INPUT,
                    "Runtime " + d.runtimeId() + " does not support action '" + request.action() + "'"
            );
        }
        return ResolutionOutcome.ok(runtime);
    }
}
