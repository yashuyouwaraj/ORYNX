package com.orynx.auth.sso;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "scim_tokens",
        uniqueConstraints = @UniqueConstraint(name = "uk_scim_tokens_hash", columnNames = {"token_hash"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScimTokenEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_key", nullable = false, length = 64, updatable = false)
    private String orgKey;

    @Column(name = "token_hash", nullable = false, length = 64, updatable = false)
    private String tokenHash;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
