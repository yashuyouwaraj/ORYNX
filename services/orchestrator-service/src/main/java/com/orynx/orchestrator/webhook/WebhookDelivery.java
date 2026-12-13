package com.orynx.orchestrator.webhook;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(
        name = "webhook_deliveries",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_webhook_delivery_idemp", columnNames = {"trigger_id", "delivery_id"})
        },
        indexes = {
                @Index(name = "idx_webhook_deliveries_trigger_ts", columnList = "trigger_id, received_at, id"),
                @Index(name = "idx_webhook_deliveries_active_poll", columnList = "status, next_attempt_at, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WebhookDelivery {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "trigger_id", nullable = false, updatable = false)
    private Long triggerId;

    @Column(name = "delivery_id", nullable = false, length = 128, updatable = false)
    private String deliveryId;

    @Column(name = "event_type", nullable = false, length = 64, updatable = false)
    private String eventType;

    @Column(name = "request_timestamp", nullable = false, updatable = false)
    private Long requestTimestamp;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private WebhookDeliveryStatus status;

    @Column(name = "execution_id")
    private Long executionId;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "received_at", nullable = false, updatable = false)
    private Long receivedAt;

    // Durability fields added in V18
    @Column(name = "payload_json", columnDefinition = "TEXT")
    private String payloadJson;

    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private int attemptCount = 0;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private int maxAttempts = 5;

    @Column(name = "next_attempt_at", nullable = false)
    @Builder.Default
    private Instant nextAttemptAt = Instant.now();

    @Column(name = "locked_by", length = 128)
    private String lockedBy;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "dispatched_at")
    private Instant dispatchedAt;

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();
}
