package com.orynx.orchestrator.enterprise.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_audit_events")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterpriseAuditEventEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_ref_id", nullable = false)
    private Long orgRefId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "actor_role", length = 32)
    private String actorRole;

    @Column(name = "action", nullable = false, length = 64)
    private String action;

    @Column(name = "resource_type", nullable = false, length = 64)
    private String resourceType;

    @Column(name = "resource_id", length = 128)
    private String resourceId;

    @Column(name = "outcome", nullable = false, length = 32)
    private String outcome;

    @Column(name = "policy_decision", length = 64)
    private String policyDecision;

    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "details_json", columnDefinition = "TEXT")
    private String detailsJson;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;
}
