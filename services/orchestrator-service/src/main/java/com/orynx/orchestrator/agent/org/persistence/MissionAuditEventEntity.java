package com.orynx.orchestrator.agent.org.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "mission_audit_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_mission_audit_event_id", columnNames = "event_id"),
        indexes = @Index(name = "idx_mission_audit_mission_ts", columnList = "tenant_id, mission_id, created_at, id")
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MissionAuditEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "mission_ref_id", nullable = false)
    private Long missionRefId;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "mission_id", nullable = false, length = 64)
    private String missionId;

    @Column(name = "workflow_id")
    private Long workflowId;

    @Column(name = "plan_version", nullable = false)
    private Integer planVersion;

    @Column(name = "actor", nullable = false, length = 128)
    private String actor;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "from_state", length = 32)
    private String fromState;

    @Column(name = "to_state", length = 32)
    private String toState;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;
}
