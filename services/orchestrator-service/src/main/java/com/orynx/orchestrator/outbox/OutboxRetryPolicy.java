package com.orynx.orchestrator.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.random.RandomGenerator;

/**
 * Step 33A: Pure retry classification and bounded jittered exponential backoff
 * calculator for transactional outbox relay dispatch.
 */
public final class OutboxRetryPolicy {

    private static final long MIN_JITTER_FLOOR_MS = 250L;

    private OutboxRetryPolicy() {
    }

    /**
     * Computes a bounded jittered exponential backoff delay in milliseconds.
     *
     * @param failedAttemptNumber 1-based failed attempt number
     * @param initialBackoffMs    initial backoff in milliseconds
     * @param maxBackoffMs        maximum backoff cap in milliseconds
     * @param multiplier          exponential multiplier (>= 1.0)
     * @param rng                 random generator for deterministic unit testing
     */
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

    /**
     * Classifies errors that cannot succeed on retry (payload/schema corruption or oversized record).
     */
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

    /**
     * Identifies broker/transport timeout or outage errors that should trigger fail-fast
     * release of remaining unprocessed rows in the current claimed batch.
     */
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
