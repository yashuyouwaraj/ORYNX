package com.orynx.auth.sso;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "scim_users",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_scim_users_id", columnNames = {"scim_user_id"}),
                @UniqueConstraint(name = "uk_scim_users_org_name", columnNames = {"org_key", "user_name"})
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScimUserEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scim_user_id", nullable = false, length = 64, updatable = false)
    private String scimUserId;

    @Column(name = "org_key", nullable = false, length = 64, updatable = false)
    private String orgKey;

    @Column(name = "user_name", nullable = false, length = 255)
    private String userName;

    @Column(name = "role", nullable = false, length = 32)
    private String role;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
