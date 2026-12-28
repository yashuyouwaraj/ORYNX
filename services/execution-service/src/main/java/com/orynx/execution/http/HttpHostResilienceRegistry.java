package com.orynx.execution.http;

import java.time.Clock;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded, thread-safe per-host bulkhead and circuit-breaker registry for HTTP_CALL.
 * Zero external dependencies; enforces hard host-entry capacity and idle TTL eviction
 * so memory remains bounded regardless of destination host cardinality.
 */
public class HttpHostResilienceRegistry {

    public enum BreakerState {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    public static final class BulkheadRejectedException extends RuntimeException {
        private final String reason;

        public BulkheadRejectedException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        public String getReason() {
            return reason;
        }
    }

    public static final class CircuitOpenException extends RuntimeException {
        private final String reason;

        public CircuitOpenException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        public String getReason() {
            return reason;
        }
    }

    public record PermitLease(String normalizedHost, HostEntry entry, boolean halfOpenProbe) implements AutoCloseable {
        @Override
        public void close() {
            // Released via HttpHostResilienceRegistry.release(lease)
        }
    }

    static final class HostEntry {
        final Semaphore semaphore;
        final AtomicInteger inFlight = new AtomicInteger(0);
        volatile long lastUsedEpochMs;

        // Guarded by synchronized(this)
        BreakerState state = BreakerState.CLOSED;
        int consecutiveFailures = 0;
        long openedAtEpochMs = 0L;
        int halfOpenInFlight = 0;

        HostEntry(int maxConcurrent, long nowMs) {
            this.semaphore = new Semaphore(Math.max(1, maxConcurrent), true);
            this.lastUsedEpochMs = nowMs;
        }
    }

    private final ConcurrentHashMap<String, HostEntry> hosts = new ConcurrentHashMap<>();
    private final Object registryLock = new Object();

    private final int perHostMaxConcurrent;
    private final long acquireTimeoutMs;
    private final int maxTrackedHosts;
    private final long idleTtlMs;
    private final int failureThreshold;
    private final long openDurationMs;
    private final int halfOpenProbes;
    private final Clock clock;

    public HttpHostResilienceRegistry(HttpExecutionProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public HttpHostResilienceRegistry(HttpExecutionProperties properties, Clock clock) {
        HttpExecutionProperties p = properties != null ? properties : new HttpExecutionProperties();
        this.perHostMaxConcurrent = clamp(p.getPerHostMaxConcurrent(), 1, 256);
        this.acquireTimeoutMs = clampLong(p.getBulkheadAcquireTimeoutMs(), 10L, 30_000L);
        this.maxTrackedHosts = clamp(p.getMaxTrackedHosts(), 1, 4_096);
        this.idleTtlMs = clampLong(p.getHostEntryIdleTtlMs(), 1_000L, 3_600_000L);
        this.failureThreshold = clamp(p.getCircuitBreakerFailureThreshold(), 1, 100);
        this.openDurationMs = clampLong(p.getCircuitBreakerOpenDurationMs(), 100L, 600_000L);
        this.halfOpenProbes = clamp(p.getCircuitBreakerHalfOpenProbes(), 1, 16);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Checks circuit breaker state and acquires a per-host bulkhead permit before dispatch.
     * Never leaks permits or adds unbounded host entries.
     */
    public PermitLease acquire(String rawHost) throws InterruptedException {
        String host = normalizeHost(rawHost);
        long now = clock.millis();
        HostEntry entry = getOrCreateEntry(host, now);

        boolean probe = false;
        synchronized (entry) {
            entry.lastUsedEpochMs = now;
            if (entry.state == BreakerState.OPEN) {
                if (now - entry.openedAtEpochMs >= openDurationMs) {
                    entry.state = BreakerState.HALF_OPEN;
                    entry.halfOpenInFlight = 0;
                } else {
                    throw new CircuitOpenException("OPEN", "Circuit breaker OPEN for destination host");
                }
            }
            if (entry.state == BreakerState.HALF_OPEN) {
                if (entry.halfOpenInFlight >= halfOpenProbes) {
                    throw new CircuitOpenException("HALF_OPEN_LIMIT", "Circuit breaker HALF_OPEN probe limit reached");
                }
                entry.halfOpenInFlight++;
                probe = true;
            }
        }

        boolean permitAcquired = false;
        try {
            permitAcquired = entry.semaphore.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
            if (!permitAcquired) {
                throw new BulkheadRejectedException("ACQUIRE_TIMEOUT", "Per-host HTTP_CALL bulkhead acquisition timed out");
            }
            entry.inFlight.incrementAndGet();
            entry.lastUsedEpochMs = clock.millis();
            return new PermitLease(host, entry, probe);
        } catch (Throwable t) {
            if (permitAcquired) {
                entry.inFlight.updateAndGet(v -> Math.max(0, v - 1));
                entry.semaphore.release();
            }
            if (probe) {
                synchronized (entry) {
                    entry.halfOpenInFlight = Math.max(0, entry.halfOpenInFlight - 1);
                }
            }
            throw t;
        }
    }

    public void release(PermitLease lease) {
        if (lease == null) {
            return;
        }
        HostEntry entry = lease.entry();
        entry.inFlight.updateAndGet(v -> Math.max(0, v - 1));
        entry.lastUsedEpochMs = clock.millis();
        entry.semaphore.release();
        if (lease.halfOpenProbe()) {
            synchronized (entry) {
                entry.halfOpenInFlight = Math.max(0, entry.halfOpenInFlight - 1);
            }
        }
    }

    public void recordSuccess(String rawHost) {
        HostEntry entry = hosts.get(normalizeHost(rawHost));
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            entry.lastUsedEpochMs = clock.millis();
            entry.consecutiveFailures = 0;
            entry.state = BreakerState.CLOSED;
            entry.openedAtEpochMs = 0L;
        }
    }

    /**
     * Records an eligible availability failure (connect, timeout, IO, 5xx, OUTCOME_UNKNOWN).
     * Never call for SSRF violations, validation errors, secret failures, or permanent 4xx.
     */
    public void recordAvailabilityFailure(String rawHost) {
        HostEntry entry = hosts.get(normalizeHost(rawHost));
        if (entry == null) {
            return;
        }
        long now = clock.millis();
        synchronized (entry) {
            entry.lastUsedEpochMs = now;
            if (entry.state == BreakerState.HALF_OPEN) {
                entry.state = BreakerState.OPEN;
                entry.openedAtEpochMs = now;
                entry.consecutiveFailures = failureThreshold;
                return;
            }
            if (entry.state == BreakerState.CLOSED) {
                entry.consecutiveFailures++;
                if (entry.consecutiveFailures >= failureThreshold) {
                    entry.state = BreakerState.OPEN;
                    entry.openedAtEpochMs = now;
                }
            }
        }
    }

    public BreakerState getState(String rawHost) {
        HostEntry entry = hosts.get(normalizeHost(rawHost));
        if (entry == null) {
            return BreakerState.CLOSED;
        }
        synchronized (entry) {
            return entry.state;
        }
    }

    public int getTrackedHostCount() {
        return hosts.size();
    }

    public int evictIdleEntries() {
        long now = clock.millis();
        int removed = 0;
        synchronized (registryLock) {
            Iterator<Map.Entry<String, HostEntry>> it = hosts.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, HostEntry> e = it.next();
                HostEntry entry = e.getValue();
                if (entry.inFlight.get() == 0 && (now - entry.lastUsedEpochMs) >= idleTtlMs) {
                    it.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    private HostEntry getOrCreateEntry(String host, long now) {
        HostEntry existing = hosts.get(host);
        if (existing != null) {
            return existing;
        }
        synchronized (registryLock) {
            existing = hosts.get(host);
            if (existing != null) {
                return existing;
            }
            evictIdleEntriesLocked(now);
            if (hosts.size() >= maxTrackedHosts) {
                throw new BulkheadRejectedException(
                        "REGISTRY_FULL",
                        "Per-host HTTP_CALL resilience registry reached capacity limit"
                );
            }
            HostEntry created = new HostEntry(perHostMaxConcurrent, now);
            hosts.put(host, created);
            return created;
        }
    }

    private void evictIdleEntriesLocked(long now) {
        if (hosts.size() < maxTrackedHosts) {
            return;
        }
        Iterator<Map.Entry<String, HostEntry>> it = hosts.entrySet().iterator();
        while (it.hasNext()) {
            HostEntry entry = it.next().getValue();
            if (entry.inFlight.get() == 0 && (now - entry.lastUsedEpochMs) >= idleTtlMs) {
                it.remove();
            }
        }
    }

    static String normalizeHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return "unknown";
        }
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h.isBlank() ? "unknown" : h;
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        return Math.min(value, max);
    }

    private static long clampLong(long value, long min, long max) {
        if (value < min) return min;
        return Math.min(value, max);
    }
}
