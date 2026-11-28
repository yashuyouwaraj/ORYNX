package com.orynx.execution.outbox;

import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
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
 * Step 34: Domain service backing the ADMIN-only execution-service outbox control plane.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExecutionOutboxAdminService {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_REASON_LENGTH = 512;
    private static final String SERVICE_NAME = "execution-service";

    private final ExecutionOutboxRepository outboxRepository;
    private final ExecutionOutboxReplayService replayService;
    private final ExecutionOutboxProperties outboxProperties;

    @Transactional(readOnly = true)
    public ExecutionOutboxAdminDtos.ExecutionOutboxSummaryResponse getSummary() {
        long pending = outboxRepository.countByStatus(ExecutionOutboxStatus.PENDING);
        long claimed = outboxRepository.countByStatus(ExecutionOutboxStatus.CLAIMED);
        long retryWait = outboxRepository.countByStatus(ExecutionOutboxStatus.RETRY_WAIT);
        long published = outboxRepository.countByStatus(ExecutionOutboxStatus.PUBLISHED);
        long deadLettered = outboxRepository.countByStatus(ExecutionOutboxStatus.DEAD_LETTERED);

        Map<String, Long> byStatus = new LinkedHashMap<>();
        byStatus.put(ExecutionOutboxStatus.PENDING.name(), pending);
        byStatus.put(ExecutionOutboxStatus.CLAIMED.name(), claimed);
        byStatus.put(ExecutionOutboxStatus.RETRY_WAIT.name(), retryWait);
        byStatus.put(ExecutionOutboxStatus.PUBLISHED.name(), published);
        byStatus.put(ExecutionOutboxStatus.DEAD_LETTERED.name(), deadLettered);

        Instant now = Instant.now();
        Instant oldestActive = outboxRepository.findOldestCreatedAtByStatusIn(List.of(
                ExecutionOutboxStatus.PENDING,
                ExecutionOutboxStatus.CLAIMED,
                ExecutionOutboxStatus.RETRY_WAIT
        ));
        double oldestAgeSeconds = oldestActive != null
                ? Math.max(0.0, Duration.between(oldestActive, now).toMillis() / 1000.0)
                : 0.0;

        boolean writeEnabled = outboxProperties.isWriteEnabled();
        boolean relayEnabled = outboxProperties.isRelayEnabled();

        return ExecutionOutboxAdminDtos.ExecutionOutboxSummaryResponse.builder()
                .service(SERVICE_NAME)
                .pendingCount(pending)
                .claimedCount(claimed)
                .retryWaitCount(retryWait)
                .publishedCount(published)
                .deadLetteredCount(deadLettered)
                .countsByStatus(byStatus)
                .oldestPendingAgeSeconds(oldestAgeSeconds)
                .writeEnabled(writeEnabled)
                .relayEnabled(relayEnabled)
                .drainMode(!writeEnabled && relayEnabled)
                .sampledAt(now)
                .build();
    }

    @Transactional(readOnly = true)
    public ExecutionOutboxAdminDtos.ExecutionOutboxEventPageResponse listEvents(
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
        ExecutionOutboxStatus status = parseStatusFilter(statusRaw);
        String safeTopic = trimOrNull(topic, 128, "topic");
        String safeAggregateId = trimOrNull(aggregateId, 128, "aggregateId");
        String safeEventType = trimOrNull(eventType, 128, "eventType");

        Specification<ExecutionOutboxEvent> spec = (root, query, cb) -> {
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
        Page<ExecutionOutboxEvent> result = outboxRepository.findAll(spec, pageable);

        return ExecutionOutboxAdminDtos.ExecutionOutboxEventPageResponse.builder()
                .content(result.getContent().stream().map(this::toSafeDto).toList())
                .page(result.getNumber())
                .size(result.getSize())
                .totalElements(result.getTotalElements())
                .totalPages(result.getTotalPages())
                .build();
    }

    @Transactional(readOnly = true)
    public List<ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto> getReplayAudit(String eventId) {
        String safeEventId = requireValidEventId(eventId);
        List<ExecutionOutboxReplayAudit> history = replayService.getReplayHistory(safeEventId);
        if (history.isEmpty() && outboxRepository.findByEventId(safeEventId).isEmpty()) {
            throw new ExecutionOutboxAdminExceptions.EventNotFoundException(
                    "Execution outbox event not found for eventId=" + safeEventId);
        }
        return history.stream().map(this::toAuditDto).toList();
    }

    public ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto replayEvent(
            String eventId,
            String reason,
            ExecutionAdminJwtVerifier.AdminPrincipal principal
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

        String boundedReason = ExecutionObservabilitySanitizer.redactSensitiveText(reason).trim();
        try {
            ExecutionOutboxReplayAudit audit = replayService.replayDeadLetteredEvent(
                    safeEventId,
                    principal.operatorId(),
                    boundedReason
            );
            String aggregateId = outboxRepository.findByEventId(safeEventId)
                    .map(ExecutionOutboxEvent::getAggregateId)
                    .orElse("unknown");
            log.info("Admin outbox replay succeeded: service={}, eventId={}, aggregateId={}, initiatedBy={}, replaySeq={}, reason='{}', result={}",
                    SERVICE_NAME, audit.getEventId(), aggregateId, audit.getInitiatedBy(),
                    audit.getReplaySequence(), audit.getReason(), audit.getResultingStatus());
            return toAuditDto(audit);
        } catch (IllegalArgumentException ex) {
            if (ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("not found")) {
                throw new ExecutionOutboxAdminExceptions.EventNotFoundException(ex.getMessage());
            }
            throw ex;
        } catch (IllegalStateException ex) {
            throw new ExecutionOutboxAdminExceptions.EventNotReplayableException(ex.getMessage());
        }
    }

    private ExecutionOutboxAdminDtos.ExecutionOutboxEventSummaryDto toSafeDto(ExecutionOutboxEvent row) {
        String safeError = row.getLastError() != null
                ? ExecutionObservabilitySanitizer.redactSensitiveText(row.getLastError())
                : null;
        return ExecutionOutboxAdminDtos.ExecutionOutboxEventSummaryDto.builder()
                .id(row.getId())
                .eventId(row.getEventId())
                .aggregateType(row.getAggregateType())
                .aggregateId(row.getAggregateId())
                .aggregateSequence(row.getAggregateSequence())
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

    private ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto toAuditDto(ExecutionOutboxReplayAudit audit) {
        return ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto.builder()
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

    private ExecutionOutboxStatus parseStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ExecutionOutboxStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid execution outbox status filter: " + raw);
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
