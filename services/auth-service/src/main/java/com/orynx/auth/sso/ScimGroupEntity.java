package com.orynx.auth.sso;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "scim_groups",
        uniqueConstraints = @UniqueConstraint(name = "uk_scim_groups_org_ext", columnNames = {"org_key", "external_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScimGroupEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_key", nullable = false, length = 64, updatable = false)
    private String orgKey;

    @Column(name = "external_id", nullable = false, length = 128, updatable = false)
    private String externalId;

    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;

    @Column(name = "mapped_role", nullable = false, length = 32)
    private String mappedRole;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
