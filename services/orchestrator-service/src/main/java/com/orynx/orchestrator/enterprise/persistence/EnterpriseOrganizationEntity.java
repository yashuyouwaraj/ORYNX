package com.orynx.orchestrator.enterprise.persistence;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.OrgStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_organizations")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterpriseOrganizationEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_key", nullable = false, unique = true, length = 64)
    private String orgKey;

    @Column(name = "display_name", nullable = false, length = 128)
    private String displayName;

    @Column(name = "owner_user_id", nullable = false)
    private Long ownerUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private OrgStatus status = OrgStatus.ACTIVE;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
