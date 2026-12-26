package com.orynx.orchestrator.enterprise.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_workspaces")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterpriseWorkspaceEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_ref_id", nullable = false)
    private Long orgRefId;

    @Column(name = "workspace_key", nullable = false, length = 64)
    private String workspaceKey;

    @Column(name = "display_name", nullable = false, length = 128)
    private String displayName;

    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private String status = "ACTIVE";

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
