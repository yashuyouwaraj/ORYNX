package com.orynx.execution.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Step 33B: Safe batched retention cleanup for PUBLISHED execution outbox records only.
 * Never deletes PENDING, CLAIMED, RETRY_WAIT, or DEAD_LETTERED records, and
 * preserves execution_outbox_replay_audit via ON DELETE SET NULL.
 */
@Component
@Slf4j
public class ExecutionOutboxCleanupScheduler {

    private final ExecutionOutboxStore outboxStore;
    private final ExecutionOutboxProperties properties;
    private final Clock clock;

    @Autowired
    public ExecutionOutboxCleanupScheduler(
            ExecutionOutboxStore outboxStore,
            ExecutionOutboxProperties properties
    ) {
        this(outboxStore, properties, Clock.systemUTC());
    }

    public ExecutionOutboxCleanupScheduler(
            ExecutionOutboxStore outboxStore,
            ExecutionOutboxProperties properties,
            Clock clock
    ) {
        this.outboxStore = outboxStore;
        this.properties = properties;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Scheduled(fixedDelayString = "${orynx.execution.outbox.cleanup.interval-ms:3600000}")
    public void scheduledCleanup() {
        if (!properties.getCleanup().isEnabled()) {
            return;
        }
        try {
            int deleted = purgeExpiredPublishedEvents();
            if (deleted > 0) {
                log.info("Purged {} expired PUBLISHED execution outbox event(s) older than {} day(s)",
                        deleted, properties.getCleanup().getRetentionDays());
            }
        } catch (Throwable t) {
            log.error("Unhandled error during execution outbox retention cleanup: {}", t.getMessage(), t);
        }
    }

    public int purgeExpiredPublishedEvents() {
        int retentionDays = Math.max(1, properties.getCleanup().getRetentionDays());
        int batchSize = Math.max(1, properties.getCleanup().getBatchSize());
        Instant cutoff = clock.instant().minus(retentionDays, ChronoUnit.DAYS);
        return outboxStore.deletePublishedBefore(cutoff, batchSize);
    }
}
