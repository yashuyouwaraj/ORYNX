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

    @Column(name = "http_allowed_domains_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String httpAllowedDomainsJson = "[]";

    @Column(name = "http_blocked_domains_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String httpBlockedDomainsJson = "[]";

    @Column(name = "http_allowed_ports_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String httpAllowedPortsJson = "[443]";

    @Column(name = "http_allowed_methods_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String httpAllowedMethodsJson = "[\"GET\",\"HEAD\",\"OPTIONS\",\"POST\",\"PUT\",\"PATCH\",\"DELETE\"]";

    @Column(name = "http_require_approval_mutating", nullable = false)
    @Builder.Default
    private Boolean httpRequireApprovalMutating = true;

    @Column(name = "http_approval_exempt_domains_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String httpApprovalExemptDomainsJson = "[]";

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
