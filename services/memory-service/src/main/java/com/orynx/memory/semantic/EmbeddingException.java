package com.orynx.memory.semantic;

public class EmbeddingException extends RuntimeException {

    public enum ErrorCategory {
        UNAVAILABLE,
        TIMEOUT,
        RATE_LIMITED,
        INVALID_RESPONSE,
        DIMENSION_MISMATCH,
        INPUT_TOO_LARGE,
        CONFIGURATION
    }

    private final ErrorCategory category;
    private final boolean retryable;

    public EmbeddingException(ErrorCategory category, boolean retryable, String message) {
        super(message);
        this.category = category;
        this.retryable = retryable;
    }

    public EmbeddingException(ErrorCategory category, boolean retryable, String message, Throwable cause) {
        super(message, cause);
        this.category = category;
        this.retryable = retryable;
    }

    public ErrorCategory getCategory() {
        return category;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
