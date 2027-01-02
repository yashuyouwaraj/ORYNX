package com.orynx.orchestrator.selfdev;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "self_dev_proposals",
        uniqueConstraints = @UniqueConstraint(name = "uk_self_dev_prop_id", columnNames = {"proposal_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SelfDevProposalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "proposal_id", nullable = false, length = 64, updatable = false)
    private String proposalId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "repo_scope", nullable = false, length = 200)
    private String repoScope;

    @Column(name = "task_scope", nullable = false, length = 500)
    private String taskScope;

    @Column(name = "diff_summary", nullable = false, columnDefinition = "TEXT")
    private String diffSummary;

    @Column(name = "security_scan_status", nullable = false, length = 32)
    private String securityScanStatus;

    @Column(name = "sandbox_test_status", nullable = false, length = 32)
    private String sandboxTestStatus;

    @Column(name = "hitl_approval_id", length = 64)
    private String hitlApprovalId;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
