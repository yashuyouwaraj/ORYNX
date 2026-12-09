package com.orynx.orchestrator.execution;

import java.util.regex.Pattern;

/**
 * Validates and normalizes optional HTTP {@code Idempotency-Key} headers for workflow execution starts.
 */
public final class ExecutionIdempotencyKeyValidator {

    public static final int MAX_LENGTH = 128;
    private static final Pattern ALLOWED_PATTERN = Pattern.compile("^[A-Za-z0-9._:/-]{1,128}$");

    private ExecutionIdempotencyKeyValidator() {
    }

    /**
     * Normalizes and validates a raw {@code Idempotency-Key} header value.
     *
     * @param rawKey header value (may be {@code null})
     * @return trimmed key, or {@code null} when the header was omitted
     * @throws IllegalArgumentException if the key is blank, exceeds 128 characters, or contains disallowed characters
     */
    public static String normalizeAndValidate(String rawKey) {
        if (rawKey == null) {
            return null;
        }
        String trimmed = rawKey.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Idempotency-Key header must not be blank");
        }
        if (trimmed.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "Idempotency-Key header must not exceed " + MAX_LENGTH + " characters"
            );
        }
        if (!ALLOWED_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Idempotency-Key header contains invalid characters");
        }
        return trimmed;
    }
}
