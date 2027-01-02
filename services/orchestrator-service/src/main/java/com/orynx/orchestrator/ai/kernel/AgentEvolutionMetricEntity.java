package com.orynx.orchestrator.ai.kernel;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "agent_evolution_metrics",
        uniqueConstraints = @UniqueConstraint(name = "uk_agent_evo_user_key", columnNames = {"user_id", "agent_key"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AgentEvolutionMetricEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "agent_key", nullable = false, length = 128, updatable = false)
    private String agentKey;

    @Column(name = "total_tasks", nullable = false)
    private int totalTasks;

    @Column(name = "succeeded_tasks", nullable = false)
    private int succeededTasks;

    @Column(name = "failed_tasks", nullable = false)
    private int failedTasks;

    @Column(name = "trust_score", nullable = false)
    private double trustScore;

    @Column(name = "privilege_escalation_blocked", nullable = false)
    private boolean privilegeEscalationBlocked;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
