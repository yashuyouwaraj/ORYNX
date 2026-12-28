package com.orynx.orchestrator.enterprise;

/**
 * Thrown when an HTTP_CALL operation is blocked by enterprise policy, HITL approval checks,
 * secret validation, or mandatory authorization auditing.
 */
public class HttpGovernanceException extends RuntimeException {

    private final String decisionCode;

    public HttpGovernanceException(String decisionCode, String message) {
        super(message);
        this.decisionCode = decisionCode != null ? decisionCode : "DENY";
    }

    public HttpGovernanceException(String decisionCode, String message, Throwable cause) {
        super(message, cause);
        this.decisionCode = decisionCode != null ? decisionCode : "DENY";
    }

    public String getDecisionCode() {
        return decisionCode;
    }
}
