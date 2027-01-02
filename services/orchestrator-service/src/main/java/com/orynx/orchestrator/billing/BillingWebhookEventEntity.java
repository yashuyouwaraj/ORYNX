package com.orynx.orchestrator.billing;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "billing_webhook_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_billing_wh_prov_evt", columnNames = {"provider", "event_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BillingWebhookEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "provider", nullable = false, length = 24, updatable = false)
    private String provider;

    @Column(name = "event_id", nullable = false, length = 128, updatable = false)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "payload_sha256", nullable = false, length = 64)
    private String payloadSha256;

    @Column(name = "received_at", nullable = false, updatable = false)
    private Long receivedAt;
}
