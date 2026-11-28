package com.orynx.execution.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.random.RandomGenerator;

/**
 * Step 33B: Pure retry classification and bounded jittered exponential backoff
 * calculator for execution-service transactional outbox relay dispatch.
 */
public final class ExecutionOutboxRetryPolicy {

    private static final long MIN_JITTER_FLOOR_MS = 250L;

    private ExecutionOutboxRetryPolicy() {
    }

    public static long computeBackoffMs(
            int failedAttemptNumber,
            long initialBackoffMs,
            long maxBackoffMs,
            double multiplier,
            RandomGenerator rng
    ) {
        int attempt = Math.max(1, failedAttemptNumber);
        long initial = Math.max(100L, initialBackoffMs);
        long maxCap = Math.max(initial, maxBackoffMs);
        double mult = multiplier >= 1.0 ? multiplier : 2.0;

        double raw = initial * Math.pow(mult, Math.min(attempt - 1, 20));
        long capped = (raw >= maxCap || Double.isInfinite(raw) || Double.isNaN(raw))
                ? maxCap
                : Math.max(initial, Math.round(raw));

        RandomGenerator random = rng != null ? rng : ThreadLocalRandom.current();
        long floor = Math.min(MIN_JITTER_FLOOR_MS, capped);
        if (capped <= floor) {
            return capped;
        }
        return floor + random.nextLong(capped - floor + 1L);
    }

    public static boolean isNonRetryable(Throwable throwable) {
        Throwable curr = throwable;
        for (int depth = 0; curr != null && depth < 10; depth++, curr = curr.getCause()) {
            if (curr instanceof JsonProcessingException
                    || curr instanceof IllegalArgumentException
                    || curr instanceof SerializationException
                    || curr instanceof RecordTooLargeException) {
                return true;
            }
        }
        return false;
    }

    public static boolean isBrokerOutageOrTimeout(Throwable throwable) {
        if (isNonRetryable(throwable)) {
            return false;
        }
        Throwable curr = throwable;
        for (int depth = 0; curr != null && depth < 10; depth++, curr = curr.getCause()) {
            if (curr instanceof TimeoutException
                    || curr instanceof org.apache.kafka.common.errors.TimeoutException
                    || curr instanceof org.apache.kafka.common.errors.DisconnectException
                    || curr instanceof org.apache.kafka.common.errors.NetworkException
                    || curr instanceof org.apache.kafka.common.errors.RetriableException) {
                return true;
            }
        }
        return false;
    }
}
