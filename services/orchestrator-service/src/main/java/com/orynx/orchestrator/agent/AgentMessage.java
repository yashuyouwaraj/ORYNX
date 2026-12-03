package com.orynx.orchestrator.agent;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "agent_messages",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_agent_messages_idempotency", columnNames = {"idempotency_key"})
        },
        indexes = {
                @Index(name = "idx_agent_messages_exec_created", columnList = "execution_id, created_at, id"),
                @Index(name = "idx_agent_messages_wf_exec", columnList = "workflow_id, execution_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AgentMessage {

    public static final String TYPE_HANDOFF = "HANDOFF";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(name = "execution_id", nullable = false)
    private Long executionId;

    @Column(name = "generation", nullable = false)
    @Builder.Default
    private Long generation = 1L;

    @Column(name = "from_agent_key", nullable = false, length = 64)
    private String fromAgentKey;

    @Column(name = "to_agent_key", nullable = false, length = 64)
    private String toAgentKey;

    @Column(name = "source_task_key", nullable = false, length = 64)
    private String sourceTaskKey;

    @Column(name = "target_task_key", nullable = false, length = 64)
    private String targetTaskKey;

    @Column(name = "message_type", nullable = false, length = 32)
    @Builder.Default
    private String messageType = TYPE_HANDOFF;

    @Column(name = "payload_json", columnDefinition = "TEXT")
    private String payloadJson;

    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "idempotency_key", nullable = false, length = 255)
    private String idempotencyKey;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;
}
