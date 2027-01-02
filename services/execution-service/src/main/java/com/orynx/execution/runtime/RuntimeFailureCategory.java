package com.orynx.execution.runtime;

public enum RuntimeFailureCategory {
    POLICY_DENIED,
    TIMEOUT,
    CANCELLED,
    RESOURCE_LIMIT,
    ISOLATION_ERROR,
    SSRF_BLOCKED,
    EXECUTION_ERROR,
    RUNTIME_DISABLED,
    INVALID_INPUT,
    HITL_REQUIRED
}
