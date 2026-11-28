package com.orynx.execution.outbox;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Step 34: Safe, payload-free DTOs for the execution-service outbox admin control plane.
 * Never expose raw payload_json or headers_json.
 */
public final class ExecutionOutboxAdminDtos {

    private ExecutionOutboxAdminDtos() {
    }

    @Getter
    @Builder
    public static class ExecutionOutboxSummaryResponse {
        private final String service;
        private final long pendingCount;
        private final long claimedCount;
        private final long retryWaitCount;
        private final long publishedCount;
        private final long deadLetteredCount;
        private final Map<String, Long> countsByStatus;
        private final double oldestPendingAgeSeconds;
        private final boolean writeEnabled;
        private final boolean relayEnabled;
        private final boolean drainMode;
        private final Instant sampledAt;
    }

    @Getter
    @Builder
    public static class ExecutionOutboxEventSummaryDto {
        private final Long id;
        private final String eventId;
        private final String aggregateType;
        private final String aggregateId;
        private final Long aggregateSequence;
        private final String eventType;
        private final String topic;
        private final String status;
        private final Integer attemptCount;
        private final Integer maxAttempts;
        private final Integer replayCount;
        private final String lastError;
        private final Instant createdAt;
        private final Instant updatedAt;
        private final Instant publishedAt;
        private final Instant nextAttemptAt;
        private final Instant lastReplayedAt;
    }

    @Getter
    @Builder
    public static class ExecutionOutboxEventPageResponse {
        private final List<ExecutionOutboxEventSummaryDto> content;
        private final int page;
        private final int size;
        private final long totalElements;
        private final int totalPages;
    }

    @Getter
    @Builder
    public static class ExecutionOutboxReplayAuditDto {
        private final Long id;
        private final Long outboxEventId;
        private final String eventId;
        private final Integer replaySequence;
        private final Instant replayedAt;
        private final String initiatedBy;
        private final String reason;
        private final String previousStatus;
        private final String resultingStatus;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExecutionOutboxReplayRequest {
        @NotBlank(message = "Replay reason must not be blank")
        @Size(max = 512, message = "Replay reason must not exceed 512 characters")
        private String reason;
    }
}
