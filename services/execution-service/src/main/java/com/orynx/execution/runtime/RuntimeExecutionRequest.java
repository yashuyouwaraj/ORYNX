package com.orynx.execution.runtime;

import java.util.Collections;
import java.util.Map;

public record RuntimeExecutionRequest(
        RuntimeType runtimeType,
        String action,
        Map<String, Object> payload,
        RuntimeExecutionPolicy policyOverrides,
        RuntimeExecutionContext context
) {
    public RuntimeExecutionRequest {
        payload = payload != null ? Collections.unmodifiableMap(payload) : Collections.emptyMap();
        action = action != null ? action.trim() : "";
    }
}
