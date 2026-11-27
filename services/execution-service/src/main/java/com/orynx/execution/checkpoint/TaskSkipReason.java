package com.orynx.execution.checkpoint;

/**
 * Explicit reason why a DAG task settled in SKIPPED status.
 * Distinguishes benign conditional branch skips from failure-driven skips.
 */
public enum TaskSkipReason {
    /** Task's own `when` condition evaluated to false. Does not fail the workflow. */
    BRANCH_SKIPPED,
    /** Task's join policy was unsatisfied because required predecessors were branch/dependency-skipped. Does not fail the workflow. */
    DEPENDENCY_SKIPPED,
    /** At least one required upstream dependency failed (or was dependency-failed). Workflow fails. */
    DEPENDENCY_FAILED
}
