package com.orynx.execution.runtime;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public record RuntimeExecutionResult(
        boolean success,
        String status,
        Map<String, Object> output,
        String stdout,
        String stderr,
        Integer exitCode,
        long durationMs,
        RuntimeFailureCategory failureCategory,
        String errorMessage,
        boolean retryable,
        List<Map<String, Object>> emittedArtifacts,
        Map<String, Object> auditMetadata
) {
    public static RuntimeExecutionResult ok(
            Map<String, Object> output,
            String stdout,
            String stderr,
            Integer exitCode,
            long durationMs,
            Map<String, Object> auditMetadata
    ) {
        return new RuntimeExecutionResult(
                true, "COMPLETED",
                output != null ? output : Collections.emptyMap(),
                RuntimeSecretRedactor.redact(stdout != null ? stdout : ""),
                RuntimeSecretRedactor.redact(stderr != null ? stderr : ""),
                exitCode, durationMs, null, null, false,
                List.of(),
                auditMetadata != null ? auditMetadata : Collections.emptyMap()
        );
    }

    public static RuntimeExecutionResult failed(
            RuntimeFailureCategory category,
            String errorMessage,
            String stdout,
            String stderr,
            Integer exitCode,
            long durationMs,
            boolean retryable,
            Map<String, Object> auditMetadata
    ) {
        return new RuntimeExecutionResult(
                false, category == RuntimeFailureCategory.HITL_REQUIRED ? "HITL_REQUIRED" : "FAILED",
                Collections.emptyMap(),
                RuntimeSecretRedactor.redact(stdout != null ? stdout : ""),
                RuntimeSecretRedactor.redact(stderr != null ? stderr : ""),
                exitCode, durationMs, category,
                RuntimeSecretRedactor.redact(errorMessage != null ? errorMessage : "Runtime execution failed"),
                retryable, List.of(),
                auditMetadata != null ? auditMetadata : Collections.emptyMap()
        );
    }
}
