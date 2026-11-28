package com.orynx.execution.outbox;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Step 33B: Immutable append-only audit entry for operator replays of
 * DEAD_LETTERED execution-service outbox events.
 */
@Entity
@Table(name = "execution_outbox_replay_audit")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExecutionOutboxReplayAudit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "outbox_event_id")
    private Long outboxEventId;

    @Column(name = "event_id", nullable = false, length = 128)
    private String eventId;

    @Column(name = "replay_sequence", nullable = false)
    private Integer replaySequence;

    @Column(name = "replayed_at", nullable = false)
    @Builder.Default
    private Instant replayedAt = Instant.now();

    @Column(name = "initiated_by", nullable = false, length = 128)
    private String initiatedBy;

    @Column(name = "reason", nullable = false, length = 512)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(name = "previous_status", nullable = false, length = 32)
    private ExecutionOutboxStatus previousStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "resulting_status", nullable = false, length = 32)
    private ExecutionOutboxStatus resultingStatus;
}
