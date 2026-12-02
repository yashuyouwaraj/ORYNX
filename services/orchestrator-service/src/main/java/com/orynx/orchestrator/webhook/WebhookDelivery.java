package com.orynx.orchestrator.webhook;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "webhook_deliveries",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_webhook_delivery_idemp", columnNames = {"trigger_id", "delivery_id"})
        },
        indexes = {
                @Index(name = "idx_webhook_deliveries_trigger_ts", columnList = "trigger_id, received_at, id")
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
}
