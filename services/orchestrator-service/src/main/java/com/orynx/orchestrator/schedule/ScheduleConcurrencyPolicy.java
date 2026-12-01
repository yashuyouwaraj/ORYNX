package com.orynx.orchestrator.schedule;

public enum ScheduleConcurrencyPolicy {
    ALLOW,
    FORBID_OVERLAPPING,
    SKIP_IF_RUNNING
}
