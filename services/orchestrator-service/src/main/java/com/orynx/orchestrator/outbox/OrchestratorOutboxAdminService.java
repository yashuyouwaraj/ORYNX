package com.orynx.orchestrator.outbox;

import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Step 34: Domain service backing the ADMIN-only orchestrator outbox control plane.
 * Enforces bounded pagination (max 100), safe payload-free DTO projection, error redaction,
 * and audited single-event replay via {@link OutboxReplayService}.
 */
@Service
@Slf4j
public class OrchestratorOutboxAdminService {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_REASON_LENGTH = 512;
    private static final String SERVICE_NAME = "orchestrator-service";

    private final OrchestratorOutboxRepository outboxRepository;
    private final OutboxReplayService replayService;
    private final OutboxProperties outboxProperties;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder;

    @org.springframework.beans.factory.annotation.Autowired
    public OrchestratorOutboxAdminService(
            OrchestratorOutboxRepository outboxRepository,
            OutboxReplayService replayService,
            OutboxProperties outboxProperties
    ) {
        this.outboxRepository = outboxRepository;
        this.replayService = replayService;
        this.outboxProperties = outboxProperties;
    }

    @Transactional(readOnly = true)
    public OrchestratorOutboxAdminDtos.OutboxSummaryResponse getSummary() {
        long pending = outboxRepository.countByStatus(OutboxEventStatus.PENDING);
        long claimed = outboxRepository.countByStatus(OutboxEventStatus.CLAIMED);
        long retryWait = outboxRepository.countByStatus(OutboxEventStatus.RETRY_WAIT);
        long published = outboxRepository.countByStatus(OutboxEventStatus.PUBLISHED);
        long deadLettered = outboxRepository.countByStatus(OutboxEventStatus.DEAD_LETTERED);

        Map<String, Long> byStatus = new LinkedHashMap<>();
        byStatus.put(OutboxEventStatus.PENDING.name(), pending);
        byStatus.put(OutboxEventStatus.CLAIMED.name(), claimed);
        byStatus.put(OutboxEventStatus.RETRY_WAIT.name(), retryWait);
        byStatus.put(OutboxEventStatus.PUBLISHED.name(), published);
        byStatus.put(OutboxEventStatus.DEAD_LETTERED.name(), deadLettered);

        Instant now = Instant.now();
        Instant oldestActive = outboxRepository.findOldestCreatedAtByStatusIn(List.of(
                OutboxEventStatus.PENDING,
                OutboxEventStatus.CLAIMED,
                OutboxEventStatus.RETRY_WAIT
        ));
        double oldestAgeSeconds = oldestActive != null
                ? Math.max(0.0, Duration.between(oldestActive, now).toMillis() / 1000.0)
                : 0.0;

        return OrchestratorOutboxAdminDtos.OutboxSummaryResponse.builder()
                .service(SERVICE_NAME)
                .pendingCount(pending)
                .claimedCount(claimed)
                .retryWaitCount(retryWait)
                .publishedCount(published)
                .deadLetteredCount(deadLettered)
                .countsByStatus(byStatus)
                .oldestPendingAgeSeconds(oldestAgeSeconds)
                .writeEnabled(outboxProperties.isWriteEnabled())
                .relayEnabled(outboxProperties.isRelayEnabled())
                .sampledAt(now)
                .build();
    }

    @Transactional(readOnly = true)
    public OrchestratorOutboxAdminDtos.OutboxEventPageResponse listEvents(
            String statusRaw,
            String topic,
            String aggregateId,
            String eventType,
            int page,
            int size
    ) {
        if (page < 0) {
            throw new IllegalArgumentException("page must be >= 0");
        }
        int boundedSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        OutboxEventStatus status = parseStatusFilter(statusRaw);
        String safeTopic = trimOrNull(topic, 128, "topic");
        String safeAggregateId = trimOrNull(aggregateId, 128, "aggregateId");
        String safeEventType = trimOrNull(eventType, 128, "eventType");

        Specification<OrchestratorOutboxEvent> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (safeTopic != null) {
                predicates.add(cb.equal(root.get("topic"), safeTopic));
            }
            if (safeAggregateId != null) {
                predicates.add(cb.equal(root.get("aggregateId"), safeAggregateId));
            }
            if (safeEventType != null) {
                predicates.add(cb.equal(root.get("eventType"), safeEventType));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        PageRequest pageable = PageRequest.of(page, boundedSize, Sort.by(Sort.Direction.DESC, "id"));
        Page<OrchestratorOutboxEvent> result = outboxRepository.findAll(spec, pageable);

        return OrchestratorOutboxAdminDtos.OutboxEventPageResponse.builder()
                .content(result.getContent().stream().map(this::toSafeDto).toList())
                .page(result.getNumber())
                .size(result.getSize())
                .totalElements(result.getTotalElements())
                .totalPages(result.getTotalPages())
                .build();
    }

    @Transactional(readOnly = true)
    public List<OrchestratorOutboxAdminDtos.OutboxReplayAuditDto> getReplayAudit(String eventId) {
        String safeEventId = requireValidEventId(eventId);
        List<OrchestratorOutboxReplayAudit> history = replayService.getReplayHistory(safeEventId);
        if (history.isEmpty() && outboxRepository.findByEventId(safeEventId).isEmpty()) {
            throw new OutboxEventNotFoundException("Outbox event not found for eventId=" + safeEventId);
        }
        return history.stream().map(this::toAuditDto).toList();
    }

    public OrchestratorOutboxAdminDtos.OutboxReplayAuditDto replayEvent(
            String eventId,
            String reason,
            OrchestratorJwtService.AdminPrincipal principal
    ) {
        String safeEventId = requireValidEventId(eventId);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Replay reason must not be blank");
        }
        if (reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("Replay reason must not exceed " + MAX_REASON_LENGTH + " characters");
        }
        if (principal == null || principal.operatorId() == null || principal.operatorId().isBlank()) {
            throw new IllegalArgumentException("Verified ADMIN principal is required");
        }

        String boundedReason = ObservabilitySanitizer.redactSensitiveText(reason).trim();
        try {
            OrchestratorOutboxReplayAudit audit = replayService.replayDeadLetteredEvent(
                    safeEventId,
                    principal.operatorId(),
                    boundedReason
            );
            String aggregateId = outboxRepository.findByEventId(safeEventId)
                    .map(OrchestratorOutboxEvent::getAggregateId)
                    .orElse("unknown");
            log.info("Admin outbox replay succeeded: service={}, eventId={}, aggregateId={}, initiatedBy={}, replaySeq={}, reason='{}', result={}",
                    SERVICE_NAME, audit.getEventId(), aggregateId, audit.getInitiatedBy(),
                    audit.getReplaySequence(), audit.getReason(), audit.getResultingStatus());
            if (workflowEventRecorder != null && aggregateId != null && aggregateId.chars().allMatch(Character::isDigit) && !aggregateId.isBlank()) {
                workflowEventRecorder.record(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                        .workflowId(Long.parseLong(aggregateId))
                        .eventType("ADMIN_OUTBOX_REPLAY")
                        .eventCategory("ADMIN")
                        .sourceService("orchestrator-service")
                        .actorType("ADMIN")
                        .actorId(principal.operatorId())
                        .previousState(audit.getPreviousStatus() != null ? audit.getPreviousStatus().name() : null)
                        .newState(audit.getResultingStatus() != null ? audit.getResultingStatus().name() : null)
                        .outcome("INFO")
                        .causationId(audit.getEventId())
                        .message("Admin replayed dead-lettered outbox event (seq=" + audit.getReplaySequence() + ")")
                        .metadata(Map.of("outboxEventId", audit.getEventId(), "replaySequence", audit.getReplaySequence()))
                        .build());
            }
            return toAuditDto(audit);
        } catch (IllegalArgumentException ex) {
            if (ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("not found")) {
                throw new OutboxEventNotFoundException(ex.getMessage());
            }
            throw ex;
        } catch (IllegalStateException ex) {
            throw new OutboxEventNotReplayableException(ex.getMessage());
        }
    }

    private OrchestratorOutboxAdminDtos.OutboxEventSummaryDto toSafeDto(OrchestratorOutboxEvent row) {
        String safeError = row.getLastError() != null
                ? ObservabilitySanitizer.redactSensitiveText(row.getLastError())
                : null;
        return OrchestratorOutboxAdminDtos.OutboxEventSummaryDto.builder()
                .id(row.getId())
                .eventId(row.getEventId())
                .aggregateType(row.getAggregateType())
                .aggregateId(row.getAggregateId())
                .eventType(row.getEventType())
                .topic(row.getTopic())
                .status(row.getStatus() != null ? row.getStatus().name() : null)
                .attemptCount(row.getAttemptCount())
                .maxAttempts(row.getMaxAttempts())
                .replayCount(row.getReplayCount())
                .lastError(safeError)
                .createdAt(row.getCreatedAt())
                .updatedAt(row.getUpdatedAt())
                .publishedAt(row.getPublishedAt())
                .nextAttemptAt(row.getNextAttemptAt())
                .lastReplayedAt(row.getLastReplayedAt())
                .build();
    }

    private OrchestratorOutboxAdminDtos.OutboxReplayAuditDto toAuditDto(OrchestratorOutboxReplayAudit audit) {
        return OrchestratorOutboxAdminDtos.OutboxReplayAuditDto.builder()
                .id(audit.getId())
                .outboxEventId(audit.getOutboxEventId())
                .eventId(audit.getEventId())
                .replaySequence(audit.getReplaySequence())
                .replayedAt(audit.getReplayedAt())
                .initiatedBy(audit.getInitiatedBy())
                .reason(audit.getReason())
                .previousStatus(audit.getPreviousStatus() != null ? audit.getPreviousStatus().name() : null)
                .resultingStatus(audit.getResultingStatus() != null ? audit.getResultingStatus().name() : null)
                .build();
    }

    private OutboxEventStatus parseStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OutboxEventStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid outbox status filter: " + raw);
        }
    }

    private String trimOrNull(String raw, int maxLen, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(fieldName + " filter exceeds max length " + maxLen);
        }
        return trimmed;
    }

    private String requireValidEventId(String eventId) {
        if (eventId == null || eventId.isBlank() || eventId.trim().length() > 128) {
            throw new IllegalArgumentException("eventId must be non-blank and at most 128 characters");
        }
        return eventId.trim();
    }
}
