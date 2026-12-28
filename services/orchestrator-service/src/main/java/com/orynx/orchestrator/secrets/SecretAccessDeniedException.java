package com.orynx.orchestrator.secrets;

/**
 * Thrown when an authenticated caller is not authorized for an organization-scoped secret operation.
 */
public class SecretAccessDeniedException extends RuntimeException {

    public SecretAccessDeniedException(String message) {
        super(message);
    }
}
