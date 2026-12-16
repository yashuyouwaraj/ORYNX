package com.orynx.orchestrator.connector;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name = "connector_subscriptions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConnectorSubscription {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "connection_id", nullable = false, updatable = false)
    private Long connectionId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false, length = 32, updatable = false)
    private ConnectorProviderType provider;

    @Column(name = "subscription_key", nullable = false, length = 64, updatable = false)
    private String subscriptionKey;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "config_json", nullable = false, columnDefinition = "TEXT")
    private String configJson;

    @Column(name = "signing_secret_ciphertext", columnDefinition = "TEXT")
    private String signingSecretCiphertext;

    @Column(name = "signing_secret_iv", length = 64)
    private String signingSecretIv;

    @Column(name = "signing_secret_key_version")
    private Integer signingSecretKeyVersion;

    @Column(name = "external_subscription_id", length = 160)
    private String externalSubscriptionId;

    @Column(name = "poll_cursor_json", nullable = false, columnDefinition = "TEXT")
    private String pollCursorJson;

    @Column(name = "poll_interval_seconds", nullable = false)
    private int pollIntervalSeconds;

    @Column(name = "next_poll_at")
    private Instant nextPollAt;

    @Column(name = "poll_locked_by", length = 128)
    private String pollLockedBy;

    @Column(name = "poll_locked_until")
    private Instant pollLockedUntil;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ConnectorSubscriptionStatus status;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        if (updatedAt == null) updatedAt = now;
        if (configJson == null) configJson = "{}";
        if (pollCursorJson == null) pollCursorJson = "{}";
        if (pollIntervalSeconds < 15) pollIntervalSeconds = 60;
        if (status == null) status = enabled ? ConnectorSubscriptionStatus.ACTIVE : ConnectorSubscriptionStatus.DISABLED;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
