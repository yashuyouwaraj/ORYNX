package com.orynx.orchestrator.workflow.version;

import com.orynx.orchestrator.workflow.Workflow;
import jakarta.persistence.*;
import lombok.*;

/**
 * Immutable persisted snapshot of a workflow definition at a specific version number.
 * Protected against mutation by application invariants and DB trigger trg_workflow_versions_no_update.
 */
@Entity
@Table(
        name = "workflow_versions",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_wf_versions_wf_num", columnNames = {"workflow_id", "version_number"})
        },
        indexes = {
                @Index(name = "idx_wf_versions_wf_num", columnList = "workflow_id, version_number")
        }
)
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workflow_id", nullable = false, updatable = false)
    private Workflow workflow;

    @Column(name = "version_number", nullable = false, updatable = false)
    private Integer versionNumber;

    @Column(name = "name", nullable = false, updatable = false)
    private String name;

    @Column(name = "goal", nullable = false, columnDefinition = "TEXT", updatable = false)
    private String goal;

    @Column(name = "definition_json", nullable = false, columnDefinition = "TEXT", updatable = false)
    private String definitionJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "created_by_user_id", updatable = false)
    private Long createdByUserId;
}
