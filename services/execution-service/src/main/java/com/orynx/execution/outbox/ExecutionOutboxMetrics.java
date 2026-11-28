package com.orynx.execution.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Step 33B: Low-cardinality Micrometer metrics for execution-service transactional outbox.
 * Tags are strictly bounded to service="execution-service" and topic (never workflowId or eventId).
 */
@Component
@Slf4j
public class ExecutionOutboxMetrics {

    public static final String SERVICE_TAG = "execution-service";

    private final MeterRegistry meterRegistry;

    @Autowired
    public ExecutionOutboxMetrics(
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Autowired(required = false) ExecutionOutboxRepository outboxRepository
    ) {
        this.meterRegistry = meterRegistry;
        if (meterRegistry != null && outboxRepository != null) {
            Gauge.builder("orynx.outbox.pending", outboxRepository,
                            repo -> safeCount(repo, List.of(
                                    ExecutionOutboxStatus.PENDING,
                                    ExecutionOutboxStatus.CLAIMED,
                                    ExecutionOutboxStatus.RETRY_WAIT
                            )))
                    .tag("service", SERVICE_TAG)
                    .description("Current count of active (PENDING, CLAIMED, RETRY_WAIT) execution outbox events")
                    .register(meterRegistry);

            Gauge.builder("orynx.outbox.dead_letter.count", outboxRepository,
                            repo -> safeCount(repo, List.of(ExecutionOutboxStatus.DEAD_LETTERED)))
                    .tag("service", SERVICE_TAG)
                    .description("Current count of DEAD_LETTERED execution outbox events awaiting operator replay")
                    .register(meterRegistry);

            Gauge.builder("orynx.outbox.oldest_pending.age.seconds", outboxRepository,
                            repo -> safeOldestAgeSeconds(repo, List.of(
                                    ExecutionOutboxStatus.PENDING,
                                    ExecutionOutboxStatus.CLAIMED,
                                    ExecutionOutboxStatus.RETRY_WAIT
                            )))
                    .tag("service", SERVICE_TAG)
                    .description("Age in seconds of the oldest active (PENDING, CLAIMED, RETRY_WAIT) execution outbox event; 0 when empty")
                    .register(meterRegistry);
        }
    }

    public void recordPublished(String topic, long dispatchLatencyMs) {
        if (meterRegistry == null) {
            return;
        }
        String safeTopic = safeTopic(topic);
        meterRegistry.counter("orynx.outbox.published.total",
                "service", SERVICE_TAG, "topic", safeTopic).increment();
        Timer.builder("orynx.outbox.dispatch.latency")
                .tag("service", SERVICE_TAG)
                .tag("topic", safeTopic)
                .register(meterRegistry)
                .record(Math.max(0L, dispatchLatencyMs), TimeUnit.MILLISECONDS);
    }

    public void recordRetry(String topic) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("orynx.outbox.retry.total",
                "service", SERVICE_TAG, "topic", safeTopic(topic)).increment();
    }

    public void recordDeadLettered(String topic) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("orynx.outbox.dead_letter.total",
                "service", SERVICE_TAG, "topic", safeTopic(topic)).increment();
    }

    public void recordFencedFinalize(String topic) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("orynx.outbox.fenced_finalize.total",
                "service", SERVICE_TAG, "topic", safeTopic(topic)).increment();
    }

    public void recordBatchReleased(int count) {
        if (meterRegistry == null || count <= 0) {
            return;
        }
        meterRegistry.counter("orynx.outbox.batch_released.total",
                "service", SERVICE_TAG).increment(count);
    }

    public void recordReplayed(String topic) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("orynx.outbox.replay.total",
                "service", SERVICE_TAG, "topic", safeTopic(topic)).increment();
    }

    private double safeCount(ExecutionOutboxRepository repo, List<ExecutionOutboxStatus> statuses) {
        try {
            return repo.countByStatusIn(statuses);
        } catch (Exception e) {
            log.debug("Failed to sample execution outbox gauge: {}", e.getMessage());
            return 0.0;
        }
    }

    private double safeOldestAgeSeconds(ExecutionOutboxRepository repo, List<ExecutionOutboxStatus> statuses) {
        try {
            Instant oldest = repo.findOldestCreatedAtByStatusIn(statuses);
            if (oldest == null) {
                return 0.0;
            }
            return Math.max(0.0, Duration.between(oldest, Instant.now()).toMillis() / 1000.0);
        } catch (Exception e) {
            log.debug("Failed to sample oldest execution outbox age gauge: {}", e.getMessage());
            return 0.0;
        }
    }

    private String safeTopic(String topic) {
        return (topic != null && !topic.isBlank()) ? topic : "unknown";
    }
}
