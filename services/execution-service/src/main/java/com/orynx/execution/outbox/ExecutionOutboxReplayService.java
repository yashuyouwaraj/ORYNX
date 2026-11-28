package com.orynx.execution.outbox;

import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Step 33B: Atomic operator replay service for DEAD_LETTERED execution outbox events.
 * Preserves an immutable append-only audit trail in execution_outbox_replay_audit
 * across multiple replays and unblocks subsequent aggregate_sequence events once published.
 */
@Service
@Slf4j
public class ExecutionOutboxReplayService {

    private static final int MAX_INITIATOR_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 512;

    private final ExecutionOutboxRepository outboxRepository;
    private final ExecutionOutboxReplayAuditRepository replayAuditRepository;
    private final ObjectProvider<ExecutionOutboxRelay> relayProvider;
    private final ExecutionOutboxMetrics outboxMetrics;
    private final Clock clock;

    @Autowired
    public ExecutionOutboxReplayService(
            ExecutionOutboxRepository outboxRepository,
            ExecutionOutboxReplayAuditRepository replayAuditRepository,
            ObjectProvider<ExecutionOutboxRelay> relayProvider,
            @Autowired(required = false) ExecutionOutboxMetrics outboxMetrics
    ) {
        this(outboxRepository, replayAuditRepository, relayProvider, outboxMetrics, Clock.systemUTC());
    }

    public ExecutionOutboxReplayService(
            ExecutionOutboxRepository outboxRepository,
            ExecutionOutboxReplayAuditRepository replayAuditRepository,
            ObjectProvider<ExecutionOutboxRelay> relayProvider,
            ExecutionOutboxMetrics outboxMetrics,
            Clock clock
    ) {
        this.outboxRepository = outboxRepository;
        this.replayAuditRepository = replayAuditRepository;
        this.relayProvider = relayProvider;
        this.outboxMetrics = outboxMetrics;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Transactional
    public ExecutionOutboxReplayAudit replayDeadLetteredEvent(
            String eventId,
            String initiatedBy,
            String reason
    ) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be null or blank");
        }
        String safeInitiator = sanitizeBounded(initiatedBy, MAX_INITIATOR_LENGTH, "initiatedBy");
        String safeReason = sanitizeBounded(reason, MAX_REASON_LENGTH, "reason");

        ExecutionOutboxEvent event = outboxRepository.findByEventIdForUpdate(eventId)
                .orElseThrow(() -> new IllegalArgumentException("Execution outbox event not found for eventId=" + eventId));

        if (event.getStatus() != ExecutionOutboxStatus.DEAD_LETTERED) {
            throw new IllegalStateException(
                    "Only DEAD_LETTERED execution outbox events can be replayed (eventId=" + eventId
                            + ", currentStatus=" + event.getStatus() + ")"
            );
        }

        Instant now = clock.instant();
        ExecutionOutboxStatus previousStatus = event.getStatus();
        int nextReplaySeq = (event.getReplayCount() != null ? event.getReplayCount() : 0) + 1;

        event.setStatus(ExecutionOutboxStatus.PENDING);
        event.setAttemptCount(0);
        event.setNextAttemptAt(now);
        event.setLockedBy(null);
        event.setLockedUntil(null);
        event.setReplayCount(nextReplaySeq);
        event.setLastReplayedAt(now);
        event.setUpdatedAt(now);
        outboxRepository.save(event);

        ExecutionOutboxReplayAudit audit = ExecutionOutboxReplayAudit.builder()
                .outboxEventId(event.getId())
                .eventId(event.getEventId())
                .replaySequence(nextReplaySeq)
                .replayedAt(now)
                .initiatedBy(safeInitiator)
                .reason(safeReason)
                .previousStatus(previousStatus)
                .resultingStatus(ExecutionOutboxStatus.PENDING)
                .build();
        ExecutionOutboxReplayAudit savedAudit = replayAuditRepository.save(audit);

        registerPostCommitActions(event.getTopic());
        log.info("Replayed DEAD_LETTERED execution outbox eventId={} (id={}, replaySeq={}, initiatedBy={})",
                event.getEventId(), event.getId(), nextReplaySeq, safeInitiator);
        return savedAudit;
    }

    @Transactional(readOnly = true)
    public List<ExecutionOutboxReplayAudit> getReplayHistory(String eventId) {
        return replayAuditRepository.findByEventIdOrderByReplaySequenceAsc(eventId);
    }

    private void registerPostCommitActions(String topic) {
        Runnable postCommit = () -> {
            if (outboxMetrics != null) {
                outboxMetrics.recordReplayed(topic);
            }
            if (relayProvider != null) {
                ExecutionOutboxRelay relay = relayProvider.getIfAvailable();
                if (relay != null) {
                    relay.triggerAsyncWakeup();
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    postCommit.run();
                }
            });
        } else {
            postCommit.run();
        }
    }

    private String sanitizeBounded(String raw, int maxLen, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        String sanitized = ExecutionObservabilitySanitizer.redactSensitiveText(raw).trim();
        if (sanitized.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank after sanitization");
        }
        return sanitized.length() > maxLen ? sanitized.substring(0, maxLen) : sanitized;
    }
}
