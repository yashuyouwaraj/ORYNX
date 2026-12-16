package com.orynx.orchestrator.connector;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name = "connector_connections")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConnectorConnection {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false, length = 32, updatable = false)
    private ConnectorProviderType provider;

    @Column(name = "display_name", nullable = false, length = 160)
    private String displayName;

    @Column(name = "external_account_id", nullable = false, length = 160, updatable = false)
    private String externalAccountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_type", nullable = false, length = 32, updatable = false)
    private ConnectorAuthType authType;

    @Column(name = "scopes", nullable = false, columnDefinition = "TEXT")
    private String scopes;

    @Column(name = "credentials_ciphertext", nullable = false, columnDefinition = "TEXT")
    private String credentialsCiphertext;

    @Column(name = "credentials_iv", nullable = false, length = 64)
    private String credentialsIv;

    @Column(name = "credentials_key_version", nullable = false)
    private int credentialsKeyVersion;

    @Column(name = "metadata_json", nullable = false, columnDefinition = "TEXT")
    private String metadataJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ConnectorConnectionStatus status;

    @Column(name = "token_expires_at")
    private Instant tokenExpiresAt;

    @Column(name = "last_refreshed_at")
    private Instant lastRefreshedAt;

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
        if (scopes == null) scopes = "[]";
        if (metadataJson == null) metadataJson = "{}";
        if (status == null) status = ConnectorConnectionStatus.ACTIVE;
        if (credentialsKeyVersion <= 0) credentialsKeyVersion = 1;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
