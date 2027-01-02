package com.orynx.memory.graph;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "memory_graph_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_mem_graph_outbox_event_id", columnNames = {"event_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryGraphOutboxEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 64, updatable = false)
    private String eventId;

    @Column(name = "operation", nullable = false, length = 24)
    private String operation;

    @Column(name = "entity_type", nullable = false, length = 24)
    private String entityType;

    @Column(name = "entity_id", nullable = false, length = 96)
    private String entityId;

    @Column(name = "payload_json", nullable = false, columnDefinition = "TEXT")
    private String payloadJson;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
