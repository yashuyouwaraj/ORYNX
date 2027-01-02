package com.orynx.orchestrator.plugin;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "plugin_audit_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_plugin_audit_event_id", columnNames = {"event_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PluginAuditEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 64, updatable = false)
    private String eventId;

    @Column(name = "plugin_key", nullable = false, length = 64)
    private String pluginKey;

    @Column(name = "plugin_version", length = 32)
    private String pluginVersion;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "action", nullable = false, length = 40)
    private String action;

    @Column(name = "outcome", nullable = false, length = 24)
    private String outcome;

    @Column(name = "detail", length = 500)
    private String detail;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
