package com.orynx.execution.dag;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongUnaryOperator;

/**
 * Overflow-safe exponential backoff calculator with full jitter and bounded HTTP Retry-After support.
 *
 * Bounds:
 * - initialBackoffMs: [0, MAX_ALLOWED_BACKOFF_MS (60_000)]
 * - maxBackoffMs: [initialBackoffMs, MAX_ALLOWED_BACKOFF_MS (60_000)]
 * - multiplier: [1.0, MAX_ALLOWED_MULTIPLIER (10.0)]
 */
public final class RetryBackoffCalculator {

    public static final long MAX_ALLOWED_BACKOFF_MS = 60_000L;
    public static final double MIN_ALLOWED_MULTIPLIER = 1.0;
    public static final double MAX_ALLOWED_MULTIPLIER = 10.0;

    public record RetryPolicy(
            long initialBackoffMs,
            long maxBackoffMs,
            double backoffMultiplier,
            boolean jitterEnabled
    ) {
        public static RetryPolicy defaults(DagExecutionProperties props) {
            long init = props != null ? clampBackoff(props.getDefaultInitialBackoffMs()) : 500L;
            long max = props != null ? clampBackoff(props.getDefaultMaxBackoffMs()) : 30_000L;
            if (max < init) {
                max = init;
            }
            double mult = props != null ? clampMultiplier(props.getDefaultBackoffMultiplier()) : 2.0;
            boolean jitter = props == null || props.isDefaultJitterEnabled();
            return new RetryPolicy(init, max, mult, jitter);
        }

        public static RetryPolicy fromMap(Map<String, Object> raw, DagExecutionProperties props) {
            RetryPolicy def = defaults(props);
            if (raw == null || raw.isEmpty()) {
                return def;
            }
            boolean hasInit = raw.containsKey("initialBackoffMs") && raw.get("initialBackoffMs") instanceof Number;
            boolean hasMax = raw.containsKey("maxBackoffMs") && raw.get("maxBackoffMs") instanceof Number;
            long init = hasInit
                    ? clampBackoff(((Number) raw.get("initialBackoffMs")).longValue())
                    : def.initialBackoffMs;
            long max = hasMax
                    ? clampBackoff(((Number) raw.get("maxBackoffMs")).longValue())
                    : def.maxBackoffMs;
            if (!hasInit && hasMax && init > max) {
                init = max;
            }
            if (max < init) {
                max = init;
            }
            double mult = raw.containsKey("backoffMultiplier") && raw.get("backoffMultiplier") instanceof Number n
                    ? clampMultiplier(n.doubleValue())
                    : def.backoffMultiplier;
            boolean jitter = raw.containsKey("jitter") && raw.get("jitter") instanceof Boolean b
                    ? b
                    : def.jitterEnabled;
            return new RetryPolicy(init, max, mult, jitter);
        }
    }

    public record ComputedBackoff(long delayMs, boolean retryAfterApplied) {}

    private RetryBackoffCalculator() {}

    /**
     * Computes bounded retry delay in milliseconds using exponential backoff + full jitter,
     * integrating an optional bounded Retry-After hint from HTTP 429/503 responses.
     *
     * @param policy        validated retry policy
     * @param failedAttempt 1-based attempt number that just failed (1 = first failure)
     * @param retryAfterMs  optional server-supplied Retry-After hint in ms (may be null)
     * @return bounded delay in milliseconds within [0, policy.maxBackoffMs()]
     */
    public static long computeDelayMs(RetryPolicy policy, int failedAttempt, Long retryAfterMs) {
        return computeBackoff(policy, failedAttempt, retryAfterMs).delayMs();
    }

    static long computeDelayMs(
            RetryPolicy policy,
            int failedAttempt,
            Long retryAfterMs,
            LongUnaryOperator fullJitterRandom
    ) {
        return computeBackoff(policy, failedAttempt, retryAfterMs, fullJitterRandom).delayMs();
    }

    /**
     * Computes bounded retry delay and accurately attributes whether the server-supplied
     * Retry-After hint governed the selected delay (true only when bounded Retry-After > computed backoff).
     */
    public static ComputedBackoff computeBackoff(RetryPolicy policy, int failedAttempt, Long retryAfterMs) {
        return computeBackoff(policy, failedAttempt, retryAfterMs, bound ->
                bound <= 0 ? 0L : ThreadLocalRandom.current().nextLong(bound + 1));
    }

    static ComputedBackoff computeBackoff(
            RetryPolicy policy,
            int failedAttempt,
            Long retryAfterMs,
            LongUnaryOperator fullJitterRandom
    ) {
        if (policy == null) {
            return new ComputedBackoff(0L, false);
        }
        long maxBackoff = clampBackoff(policy.maxBackoffMs());
        if (maxBackoff <= 0L) {
            return new ComputedBackoff(0L, false);
        }

        long expCap = computeExponentialCapMs(policy, failedAttempt, maxBackoff);
        long computed = policy.jitterEnabled()
                ? (expCap <= 0L ? 0L : Math.min(expCap, Math.max(0L, fullJitterRandom.applyAsLong(expCap))))
                : expCap;

        if (retryAfterMs != null && retryAfterMs > 0L) {
            long boundedHint = Math.min(retryAfterMs, maxBackoff);
            if (boundedHint > computed) {
                return new ComputedBackoff(boundedHint, true);
            }
        }
        return new ComputedBackoff(Math.min(computed, maxBackoff), false);
    }

    static long computeExponentialCapMs(RetryPolicy policy, int failedAttempt, long maxBackoff) {
        long init = clampBackoff(policy.initialBackoffMs());
        if (init <= 0L) {
            return 0L;
        }
        int exponent = Math.max(0, failedAttempt - 1);
        double mult = clampMultiplier(policy.backoffMultiplier());
        double scaled = init * Math.pow(mult, exponent);
        if (Double.isNaN(scaled) || Double.isInfinite(scaled) || scaled >= maxBackoff) {
            return maxBackoff;
        }
        return Math.max(0L, Math.round(scaled));
    }

    private static long clampBackoff(long ms) {
        if (ms <= 0L) {
            return 0L;
        }
        return Math.min(ms, MAX_ALLOWED_BACKOFF_MS);
    }

    private static double clampMultiplier(double mult) {
        if (Double.isNaN(mult) || Double.isInfinite(mult) || mult < MIN_ALLOWED_MULTIPLIER) {
            return MIN_ALLOWED_MULTIPLIER;
        }
        return Math.min(mult, MAX_ALLOWED_MULTIPLIER);
    }
}
