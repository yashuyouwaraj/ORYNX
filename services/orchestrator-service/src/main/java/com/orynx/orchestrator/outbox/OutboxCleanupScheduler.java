package com.orynx.orchestrator.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Step 33A: Safe batched retention cleanup for PUBLISHED outbox records only.
 * Never deletes PENDING, CLAIMED, RETRY_WAIT, or DEAD_LETTERED records, and
 * preserves orchestrator_outbox_replay_audit via ON DELETE SET NULL.
 */
@Component
@Slf4j
public class OutboxCleanupScheduler {

    private final OrchestratorOutboxStore outboxStore;
    private final OutboxProperties properties;
    private final Clock clock;

    @Autowired
    public OutboxCleanupScheduler(
            OrchestratorOutboxStore outboxStore,
            OutboxProperties properties
    ) {
        this(outboxStore, properties, Clock.systemUTC());
    }

    public OutboxCleanupScheduler(
            OrchestratorOutboxStore outboxStore,
            OutboxProperties properties,
            Clock clock
    ) {
        this.outboxStore = outboxStore;
        this.properties = properties;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Scheduled(fixedDelayString = "${orynx.outbox.cleanup.interval-ms:3600000}")
    public void scheduledCleanup() {
        if (!properties.getCleanup().isEnabled()) {
            return;
        }
        try {
            int deleted = purgeExpiredPublishedEvents();
            if (deleted > 0) {
                log.info("Purged {} expired PUBLISHED outbox event(s) older than {} day(s)",
                        deleted, properties.getCleanup().getRetentionDays());
            }
        } catch (Throwable t) {
            log.error("Unhandled error during outbox retention cleanup: {}", t.getMessage(), t);
        }
    }

    public int purgeExpiredPublishedEvents() {
        int retentionDays = Math.max(1, properties.getCleanup().getRetentionDays());
        int batchSize = Math.max(1, properties.getCleanup().getBatchSize());
        Instant cutoff = clock.instant().minus(retentionDays, ChronoUnit.DAYS);
        return outboxStore.deletePublishedBefore(cutoff, batchSize);
    }
}
