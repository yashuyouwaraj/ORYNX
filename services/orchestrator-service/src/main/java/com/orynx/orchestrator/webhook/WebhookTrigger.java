package com.orynx.orchestrator.webhook;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "webhook_triggers",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_webhook_triggers_key", columnNames = {"trigger_key"})
        },
        indexes = {
                @Index(name = "idx_webhook_triggers_user", columnList = "user_id, id"),
                @Index(name = "idx_webhook_triggers_workflow", columnList = "workflow_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WebhookTrigger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "workflow_id", nullable = false, updatable = false)
    private Long workflowId;

    @Column(name = "trigger_key", nullable = false, length = 64, updatable = false)
    private String triggerKey;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "encrypted_secret", nullable = false, columnDefinition = "TEXT")
    private String encryptedSecret;

    @Column(name = "secret_iv", nullable = false, length = 64)
    private String secretIv;

    @Column(name = "secret_key_version", nullable = false)
    private int secretKeyVersion;

    @Column(name = "replay_window_seconds", nullable = false)
    @Builder.Default
    private int replayWindowSeconds = 300;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
