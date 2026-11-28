package com.orynx.execution.outbox;

public final class ExecutionOutboxAdminExceptions {

    private ExecutionOutboxAdminExceptions() {
    }

    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException(String message) {
            super(message);
        }
    }

    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException(String message) {
            super(message);
        }
    }

    public static class EventNotFoundException extends RuntimeException {
        public EventNotFoundException(String message) {
            super(message);
        }
    }

    public static class EventNotReplayableException extends RuntimeException {
        public EventNotReplayableException(String message) {
            super(message);
        }
    }
}
