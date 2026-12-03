package com.orynx.orchestrator.agent;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "agents",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_agents_user_key", columnNames = {"user_id", "agent_key"})
        },
        indexes = {
                @Index(name = "idx_agents_user_status", columnList = "user_id, status, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Agent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "agent_key", nullable = false, length = 64)
    private String agentKey;

    @Column(name = "display_name", nullable = false, length = 128)
    private String displayName;

    @Column(name = "role", nullable = false, length = 64)
    private String role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private AgentStatus status = AgentStatus.ACTIVE;

    @Column(name = "allowed_capabilities_json", columnDefinition = "TEXT")
    private String allowedCapabilitiesJson;

    @Column(name = "metadata_json", columnDefinition = "TEXT")
    private String metadataJson;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
