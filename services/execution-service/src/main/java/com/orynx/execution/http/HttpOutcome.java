package com.orynx.execution.http;

/**
 * Bounded, explicit HTTP_CALL execution outcome taxonomy (WS-4A).
 * Conservative by design: any failure where request transmission cannot be ruled out
 * MUST be classified as OUTCOME_UNKNOWN.
 */
public enum HttpOutcome {
    NOT_DISPATCHED,
    PROVIDER_ACCEPTED,
    PROVIDER_REJECTED,
    RETRYABLE_PROVIDER_RESPONSE,
    OUTCOME_UNKNOWN
}
