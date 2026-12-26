package com.orynx.orchestrator.enterprise.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_policies")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterprisePolicyEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_ref_id", nullable = false, unique = true)
    private Long orgRefId;

    @Column(name = "allowed_providers_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String allowedProvidersJson = "[\"nvidia\"]";

    @Column(name = "allowed_models_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String allowedModelsJson = "[]";

    @Column(name = "max_context_tokens", nullable = false)
    @Builder.Default
    private Integer maxContextTokens = 32_768;

    @Column(name = "daily_token_budget", nullable = false)
    @Builder.Default
    private Long dailyTokenBudget = 1_000_000L;

    @Column(name = "require_approval_external_comms", nullable = false)
    @Builder.Default
    private Boolean requireApprovalExternalComms = true;

    @Column(name = "require_approval_prod_deploy", nullable = false)
    @Builder.Default
    private Boolean requireApprovalProdDeploy = true;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
