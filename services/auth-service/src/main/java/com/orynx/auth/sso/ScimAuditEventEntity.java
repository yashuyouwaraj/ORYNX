package com.orynx.auth.sso;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "scim_audit_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_scim_audit_event_id", columnNames = {"event_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScimAuditEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 64, updatable = false)
    private String eventId;

    @Column(name = "org_key", nullable = false, length = 64)
    private String orgKey;

    @Column(name = "action", nullable = false, length = 40)
    private String action;

    @Column(name = "target_id", length = 128)
    private String targetId;

    @Column(name = "outcome", nullable = false, length = 24)
    private String outcome;

    @Column(name = "detail", length = 500)
    private String detail;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
