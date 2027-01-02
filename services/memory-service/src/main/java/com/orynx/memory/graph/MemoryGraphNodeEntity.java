package com.orynx.memory.graph;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "memory_graph_nodes",
        uniqueConstraints = @UniqueConstraint(name = "uk_mem_graph_nodes_id", columnNames = {"node_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryGraphNodeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "node_id", nullable = false, length = 96, updatable = false)
    private String nodeId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "node_type", nullable = false, length = 40)
    private String nodeType;

    @Column(name = "label", nullable = false, length = 200)
    private String label;

    @Column(name = "provenance_ref", length = 200)
    private String provenanceRef;

    @Column(name = "properties_json", columnDefinition = "TEXT")
    private String propertiesJson;

    @Column(name = "expires_at")
    private Long expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
