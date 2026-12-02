package com.orynx.orchestrator.hitl;

public enum HumanWaitStatus {
    PENDING,
    APPROVED,
    REJECTED,
    SIGNALLED,
    CANCELLED,
    TIMED_OUT;

    public boolean isTerminal() {
        return this != PENDING;
    }
}
