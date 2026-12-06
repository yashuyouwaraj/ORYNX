package com.orynx.memory.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Bounded-cardinality Micrometer metrics for memory-service CRUD and snapshot operations.
 * Never attaches high-cardinality identifiers (userId, workflowId, executionId, taskId, requestId,
 * scopeKey, or memoryKey) as metric tags.
 */
@Component
public class MemoryMetrics {

    private static final Set<String> ALLOWED_OPERATIONS = Set.of(
            "upsert", "get", "lookup", "list", "delete", "snapshot"
    );
    private static final Set<String> ALLOWED_OUTCOMES = Set.of(
            "created", "updated", "success", "not_found", "validation_error", "conflict", "unauthorized", "error"
    );

    private final MeterRegistry meterRegistry;

    @Autowired
    public MemoryMetrics(@Autowired(required = false) MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordOperation(String operation, String outcome, long durationNanos) {
        if (meterRegistry == null) {
            return;
        }
        String opTag = normalizeOperation(operation);
        String outcomeTag = normalizeOutcome(outcome);

        Counter.builder("orynx.memory.operations.total")
                .tag("operation", opTag)
                .tag("outcome", outcomeTag)
                .description("Total memory-service operations by bounded operation and outcome")
                .register(meterRegistry)
                .increment();

        if (durationNanos >= 0L) {
            Timer.builder("orynx.memory.operation.duration")
                    .tag("operation", opTag)
                    .description("Latency of memory-service operations")
                    .register(meterRegistry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void recordSnapshotEntries(int totalEntries) {
        if (meterRegistry == null || totalEntries < 0) {
            return;
        }
        DistributionSummary.builder("orynx.memory.snapshot.entries")
                .description("Number of memory entries included in execution snapshot bundles")
                .register(meterRegistry)
                .record(totalEntries);
    }

    private static String normalizeOperation(String raw) {
        if (raw == null) {
            return "error";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_OPERATIONS.contains(normalized) ? normalized : "error";
    }

    private static String normalizeOutcome(String raw) {
        if (raw == null) {
            return "error";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_OUTCOMES.contains(normalized) ? normalized : "error";
    }
}
