package com.orynx.orchestrator.schedule;

public enum ScheduleDispatchStatus {
    CLAIMED,
    DISPATCHED,
    SKIPPED_CONCURRENCY,
    SKIPPED_MISSED,
    FAILED
}
