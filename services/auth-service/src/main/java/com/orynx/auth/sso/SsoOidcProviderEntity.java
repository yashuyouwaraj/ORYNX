package com.orynx.auth.sso;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "sso_oidc_providers",
        uniqueConstraints = @UniqueConstraint(name = "uk_sso_oidc_org_key", columnNames = {"org_key"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SsoOidcProviderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_key", nullable = false, length = 64, updatable = false)
    private String orgKey;

    @Column(name = "issuer_uri", nullable = false, length = 255)
    private String issuerUri;

    @Column(name = "client_id", nullable = false, length = 128)
    private String clientId;

    @Column(name = "allowed_domains", length = 500)
    private String allowedDomains;

    @Column(name = "default_role", nullable = false, length = 32)
    private String defaultRole;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
