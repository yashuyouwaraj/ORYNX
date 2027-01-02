package com.orynx.memory.graph;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "memory_graph_edges",
        uniqueConstraints = @UniqueConstraint(name = "uk_mem_graph_edges_id", columnNames = {"edge_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryGraphEdgeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "edge_id", nullable = false, length = 96, updatable = false)
    private String edgeId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "source_node_id", nullable = false, length = 96)
    private String sourceNodeId;

    @Column(name = "target_node_id", nullable = false, length = 96)
    private String targetNodeId;

    @Column(name = "relation_type", nullable = false, length = 64)
    private String relationType;

    @Column(name = "provenance_ref", length = 200)
    private String provenanceRef;

    @Column(name = "weight", nullable = false)
    private double weight;

    @Column(name = "properties_json", columnDefinition = "TEXT")
    private String propertiesJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
