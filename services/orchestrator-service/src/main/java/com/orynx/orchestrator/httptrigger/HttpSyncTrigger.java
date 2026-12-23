package com.orynx.orchestrator.httptrigger;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "http_sync_triggers",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_http_sync_triggers_key", columnNames = {"trigger_key"})
        },
        indexes = {
                @Index(name = "idx_http_sync_triggers_user", columnList = "user_id, id"),
                @Index(name = "idx_http_sync_triggers_workflow", columnList = "workflow_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class HttpSyncTrigger {

    public enum HttpTriggerMethod {
        GET, POST, PUT, PATCH
    }

    public enum AuthMode {
        JWT, API_KEY
    }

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

    @Enumerated(EnumType.STRING)
    @Column(name = "http_method", nullable = false, length = 10)
    @Builder.Default
    private HttpTriggerMethod httpMethod = HttpTriggerMethod.POST;

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_mode", nullable = false, length = 16)
    @Builder.Default
    private AuthMode authMode = AuthMode.JWT;

    @Column(name = "encrypted_api_key", columnDefinition = "TEXT")
    private String encryptedApiKey;

    @Column(name = "api_key_iv", length = 64)
    private String apiKeyIv;

    @Column(name = "api_key_key_version")
    private Integer apiKeyKeyVersion;

    @Column(name = "response_status", nullable = false)
    @Builder.Default
    private int responseStatus = 200;

    @Column(name = "response_timeout_ms", nullable = false)
    @Builder.Default
    private int responseTimeoutMs = 15000;

    @Column(name = "max_concurrent", nullable = false)
    @Builder.Default
    private int maxConcurrent = 10;

    @Column(name = "response_headers_json", columnDefinition = "TEXT")
    private String responseHeadersJson;

    @Column(name = "response_field_path", length = 128)
    private String responseFieldPath;

    @Column(name = "required_fields_json", columnDefinition = "TEXT")
    private String requiredFieldsJson;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
