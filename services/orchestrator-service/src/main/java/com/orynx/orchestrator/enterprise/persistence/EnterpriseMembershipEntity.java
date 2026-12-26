package com.orynx.orchestrator.enterprise.persistence;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.EnterpriseRole;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.MembershipStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_memberships")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterpriseMembershipEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_ref_id", nullable = false)
    private Long orgRefId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 32)
    private EnterpriseRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private MembershipStatus status = MembershipStatus.ACTIVE;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
