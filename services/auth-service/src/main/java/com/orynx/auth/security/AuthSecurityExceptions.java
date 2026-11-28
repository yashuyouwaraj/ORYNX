package com.orynx.auth.security;

/**
 * Step 36: Domain-specific authentication and access-control exceptions mapped to
 * safe, non-enumerating HTTP responses by GlobalExceptionHandler.
 */
public final class AuthSecurityExceptions {

    private AuthSecurityExceptions() {
    }

    public static class InvalidCredentialsException extends RuntimeException {
        public InvalidCredentialsException() {
            super("Invalid email or password");
        }
    }

    public static class DuplicateEmailException extends RuntimeException {
        public DuplicateEmailException() {
            super("Registration could not be completed");
        }
    }

    public static class PasswordPolicyViolationException extends RuntimeException {
        public PasswordPolicyViolationException(String message) {
            super(message);
        }
    }

    public static class LoginThrottledException extends RuntimeException {
        private final long retryAfterSeconds;

        public LoginThrottledException(long retryAfterSeconds) {
            super("Too many authentication attempts. Please try again later.");
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long getRetryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    public static class AuthInfrastructureUnavailableException extends RuntimeException {
        public AuthInfrastructureUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class ForbiddenOperationException extends RuntimeException {
        public ForbiddenOperationException(String message) {
            super(message);
        }
    }

    public static class UserNotFoundException extends RuntimeException {
        public UserNotFoundException(String message) {
            super(message);
        }
    }
}
