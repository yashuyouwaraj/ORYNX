package com.orynx.orchestrator.outbox;

import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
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
 * Step 33A: Atomic operator replay service for DEAD_LETTERED outbox events.
 * Preserves an immutable append-only audit trail in orchestrator_outbox_replay_audit
 * across multiple replays.
 */
@Service
@Slf4j
public class OutboxReplayService {

    private static final int MAX_INITIATOR_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 512;

    private final OrchestratorOutboxRepository outboxRepository;
    private final OrchestratorOutboxReplayAuditRepository replayAuditRepository;
    private final ObjectProvider<OrchestratorOutboxRelay> relayProvider;
    private final OutboxMetrics outboxMetrics;
    private final Clock clock;

    @Autowired
    public OutboxReplayService(
            OrchestratorOutboxRepository outboxRepository,
            OrchestratorOutboxReplayAuditRepository replayAuditRepository,
            ObjectProvider<OrchestratorOutboxRelay> relayProvider,
            @Autowired(required = false) OutboxMetrics outboxMetrics
    ) {
        this(outboxRepository, replayAuditRepository, relayProvider, outboxMetrics, Clock.systemUTC());
    }

    public OutboxReplayService(
            OrchestratorOutboxRepository outboxRepository,
            OrchestratorOutboxReplayAuditRepository replayAuditRepository,
            ObjectProvider<OrchestratorOutboxRelay> relayProvider,
            OutboxMetrics outboxMetrics,
            Clock clock
    ) {
        this.outboxRepository = outboxRepository;
        this.replayAuditRepository = replayAuditRepository;
        this.relayProvider = relayProvider;
        this.outboxMetrics = outboxMetrics;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Atomically replays a DEAD_LETTERED outbox event back to PENDING and appends
     * an immutable audit entry.
     */
    @Transactional
    public OrchestratorOutboxReplayAudit replayDeadLetteredEvent(
            String eventId,
            String initiatedBy,
            String reason
    ) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be null or blank");
        }
        String safeInitiator = sanitizeBounded(initiatedBy, MAX_INITIATOR_LENGTH, "initiatedBy");
        String safeReason = sanitizeBounded(reason, MAX_REASON_LENGTH, "reason");

        OrchestratorOutboxEvent event = outboxRepository.findByEventIdForUpdate(eventId)
                .orElseThrow(() -> new IllegalArgumentException("Outbox event not found for eventId=" + eventId));

        if (event.getStatus() != OutboxEventStatus.DEAD_LETTERED) {
            throw new IllegalStateException(
                    "Only DEAD_LETTERED outbox events can be replayed (eventId=" + eventId
                            + ", currentStatus=" + event.getStatus() + ")"
            );
        }

        Instant now = clock.instant();
        OutboxEventStatus previousStatus = event.getStatus();
        int nextReplaySeq = (event.getReplayCount() != null ? event.getReplayCount() : 0) + 1;

        event.setStatus(OutboxEventStatus.PENDING);
        event.setAttemptCount(0);
        event.setNextAttemptAt(now);
        event.setLockedBy(null);
        event.setLockedUntil(null);
        event.setReplayCount(nextReplaySeq);
        event.setLastReplayedAt(now);
        event.setUpdatedAt(now);
        outboxRepository.save(event);

        OrchestratorOutboxReplayAudit audit = OrchestratorOutboxReplayAudit.builder()
                .outboxEventId(event.getId())
                .eventId(event.getEventId())
                .replaySequence(nextReplaySeq)
                .replayedAt(now)
                .initiatedBy(safeInitiator)
                .reason(safeReason)
                .previousStatus(previousStatus)
                .resultingStatus(OutboxEventStatus.PENDING)
                .build();
        OrchestratorOutboxReplayAudit savedAudit = replayAuditRepository.save(audit);

        registerPostCommitActions(event.getTopic());
        log.info("Replayed DEAD_LETTERED outbox eventId={} (id={}, replaySeq={}, initiatedBy={})",
                event.getEventId(), event.getId(), nextReplaySeq, safeInitiator);
        return savedAudit;
    }

    @Transactional(readOnly = true)
    public List<OrchestratorOutboxReplayAudit> getReplayHistory(String eventId) {
        return replayAuditRepository.findByEventIdOrderByReplaySequenceAsc(eventId);
    }

    private void registerPostCommitActions(String topic) {
        Runnable postCommit = () -> {
            if (outboxMetrics != null) {
                outboxMetrics.recordReplayed(topic);
            }
            if (relayProvider != null) {
                OrchestratorOutboxRelay relay = relayProvider.getIfAvailable();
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
        String sanitized = ObservabilitySanitizer.redactSensitiveText(raw).trim();
        if (sanitized.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank after sanitization");
        }
        return sanitized.length() > maxLen ? sanitized.substring(0, maxLen) : sanitized;
    }
}
