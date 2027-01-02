package com.orynx.memory.semantic;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Controlled background outbox drainer for Qdrant vector indexing.
 * Disabled by default; requires both orynx.memory.semantic.enabled=true and
 * orynx.memory.semantic.indexer-enabled=true.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "orynx.memory.semantic.indexer-enabled", havingValue = "true")
@Slf4j
public class MemoryVectorOutboxScheduler {

    private final SemanticMemoryService semanticMemoryService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public MemoryVectorOutboxScheduler(SemanticMemoryService semanticMemoryService) {
        this.semanticMemoryService = semanticMemoryService;
    }

    @Scheduled(fixedDelayString = "${orynx.memory.semantic.outbox-poll-interval-ms:5000}")
    public void drainOutbox() {
        if (!semanticMemoryService.isIndexerEnabled()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            semanticMemoryService.recordClaimConflict();
            log.debug("Skipping overlapping semantic memory outbox drain invocation");
            return;
        }
        try {
            int processed = semanticMemoryService.processPendingOutboxBatch();
            if (processed > 0) {
                log.info("Semantic memory outbox drained {} item(s)", processed);
            }
        } catch (Exception ex) {
            log.warn("Semantic memory outbox drain error: {}", ex.getClass().getSimpleName());
        } finally {
            running.set(false);
        }
    }
}
