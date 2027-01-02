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
    private final java.util.concurrent.atomic.AtomicLong lastSemanticIndexSuccessSeconds = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong outboxPendingGauge = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong outboxDeadLetterGauge = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong outboxOldestPendingAgeSecondsGauge = new java.util.concurrent.atomic.AtomicLong(0L);

    @Autowired
    public MemoryMetrics(@Autowired(required = false) MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        if (meterRegistry != null) {
            io.micrometer.core.instrument.Gauge.builder(
                            "orynx.memory.index.last_success_timestamp_seconds",
                            lastSemanticIndexSuccessSeconds,
                            java.util.concurrent.atomic.AtomicLong::get)
                    .description("Unix timestamp (seconds) of the last successful semantic index operation")
                    .register(meterRegistry);
            io.micrometer.core.instrument.Gauge.builder(
                            "orynx.memory.index.outbox.pending",
                            outboxPendingGauge,
                            java.util.concurrent.atomic.AtomicLong::get)
                    .description("Current count of pending semantic memory outbox events")
                    .register(meterRegistry);
            io.micrometer.core.instrument.Gauge.builder(
                            "orynx.memory.index.outbox.dead_letter",
                            outboxDeadLetterGauge,
                            java.util.concurrent.atomic.AtomicLong::get)
                    .description("Current count of dead-lettered semantic memory outbox events")
                    .register(meterRegistry);
            io.micrometer.core.instrument.Gauge.builder(
                            "orynx.memory.index.outbox.oldest_pending_age_seconds",
                            outboxOldestPendingAgeSecondsGauge,
                            java.util.concurrent.atomic.AtomicLong::get)
                    .description("Age in seconds of the oldest pending semantic memory outbox event")
                    .register(meterRegistry);
        }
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

    public void recordEmbedding(String operation, long durationNanos, String errorCategory) {
        if (meterRegistry == null) {
            return;
        }
        String opTag = ("index".equals(operation) || "search".equals(operation)) ? operation : "other";
        if (durationNanos >= 0L) {
            Timer.builder("orynx.memory.embedding.latency")
                    .tag("operation", opTag)
                    .description("Latency of embedding provider calls")
                    .register(meterRegistry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
        if (errorCategory != null && !errorCategory.isBlank()) {
            Counter.builder("orynx.memory.embedding.errors.total")
                    .tag("operation", opTag)
                    .tag("category", errorCategory.length() > 32 ? "other" : errorCategory)
                    .description("Embedding provider errors by bounded operation and category")
                    .register(meterRegistry)
                    .increment();
        }
    }

    public void recordQdrant(String operation, long durationNanos) {
        if (meterRegistry == null || durationNanos < 0L) {
            return;
        }
        String opTag = Set.of("upsert", "delete", "orphan_delete", "search").contains(operation)
                ? operation : "other";
        Timer.builder("orynx.memory.qdrant.latency")
                .tag("operation", opTag)
                .description("Latency of Qdrant vector operations")
                .register(meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    public void recordQdrantError(String operation, String category) {
        if (meterRegistry == null) {
            return;
        }
        String opTag = Set.of("upsert", "delete", "orphan_delete", "search", "ensure_collection").contains(operation)
                ? operation : "other";
        String catTag = Set.of("auth", "timeout", "transport", "http_error", "schema_mismatch", "other")
                .contains(category) ? category : "other";
        Counter.builder("orynx.memory.qdrant.errors.total")
                .tag("operation", opTag)
                .tag("category", catTag)
                .description("Qdrant vector store errors by bounded operation and category")
                .register(meterRegistry)
                .increment();
    }

    public void recordSemanticSearch(long durationNanos, String errorCategory) {
        if (meterRegistry == null) {
            return;
        }
        if (durationNanos >= 0L) {
            Timer.builder("orynx.memory.semantic.search.latency")
                    .description("End-to-end semantic memory retrieval latency")
                    .register(meterRegistry)
                    .record(durationNanos, TimeUnit.NANOSECONDS);
        }
        if (errorCategory != null && !errorCategory.isBlank()) {
            String catTag = errorCategory.length() > 32 ? "other" : errorCategory.toLowerCase(Locale.ROOT);
            Counter.builder("orynx.memory.semantic.search.errors.total")
                    .tag("category", catTag)
                    .description("Semantic memory retrieval failures by bounded category")
                    .register(meterRegistry)
                    .increment();
        }
    }

    public void recordSemanticAuthDenial(String operation) {
        if (meterRegistry == null) {
            return;
        }
        String opTag = Set.of("search", "reindex", "status", "replay", "index").contains(operation) ? operation : "other";
        Counter.builder("orynx.memory.semantic.auth_denials.total")
                .tag("operation", opTag)
                .description("Semantic memory authorization denials by bounded operation")
                .register(meterRegistry)
                .increment();
    }

    public void updateOutboxBacklog(long pending, long deadLetter, long oldestPendingAgeSeconds) {
        outboxPendingGauge.set(Math.max(0L, pending));
        outboxDeadLetterGauge.set(Math.max(0L, deadLetter));
        outboxOldestPendingAgeSecondsGauge.set(Math.max(0L, oldestPendingAgeSeconds));
    }

    public void recordSearchResults(int resultCount) {
        if (meterRegistry == null || resultCount < 0) {
            return;
        }
        DistributionSummary.builder("orynx.memory.semantic.search.results")
                .description("Verified semantic memory search results returned per query")
                .register(meterRegistry)
                .record(resultCount);
    }

    public void recordIndexOutbox(String outcome, String operation) {
        if (meterRegistry == null) {
            return;
        }
        String outTag = Set.of("enqueued", "completed", "failed", "orphan_cleaned", "dead_letter", "replayed").contains(outcome)
                ? outcome : "other";
        String opTag = ("upsert".equals(operation) || "delete".equals(operation)) ? operation : "other";
        Counter.builder("orynx.memory.index.outbox.total")
                .tag("outcome", outTag)
                .tag("operation", opTag)
                .description("Semantic memory vector outbox events by bounded outcome and operation")
                .register(meterRegistry)
                .increment();
        if ("completed".equals(outTag) || "orphan_cleaned".equals(outTag)) {
            lastSemanticIndexSuccessSeconds.set(System.currentTimeMillis() / 1000L);
        }
    }

    public void recordIndexRetry() {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("orynx.memory.index.retries.total")
                .description("Total semantic memory outbox indexing retries scheduled")
                .register(meterRegistry)
                .increment();
    }

    public void recordExpiredLeasesRecovered(int count) {
        if (meterRegistry == null || count <= 0) {
            return;
        }
        Counter.builder("orynx.memory.index.expired_leases_recovered.total")
                .description("Total expired semantic memory outbox processing leases recovered for retry")
                .register(meterRegistry)
                .increment(count);
    }

    public void recordClaimConflict() {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("orynx.memory.index.claim_conflicts.total")
                .description("Total semantic memory outbox claim or scheduler overlap conflicts")
                .register(meterRegistry)
                .increment();
    }

    public void recordStaleFinalizationRejected() {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("orynx.memory.index.stale_finalizations_rejected.total")
                .description("Total stale semantic memory outbox finalizations rejected by claim fencing")
                .register(meterRegistry)
                .increment();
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
