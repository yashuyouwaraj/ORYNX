package com.orynx.orchestrator.enterprise.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "enterprise_usage_records")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class EnterpriseUsageRecordEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 255)
    private String idempotencyKey;

    @Column(name = "org_ref_id", nullable = false)
    private Long orgRefId;

    @Column(name = "workspace_key", length = 64)
    private String workspaceKey;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "source_type", nullable = false, length = 32)
    private String sourceType;

    @Column(name = "provider", length = 64)
    private String provider;

    @Column(name = "model_id", length = 128)
    private String modelId;

    @Column(name = "prompt_tokens")
    private Integer promptTokens;

    @Column(name = "completion_tokens")
    private Integer completionTokens;

    @Column(name = "estimated_cost_usd")
    private Double estimatedCostUsd;

    @Column(name = "failed", nullable = false)
    @Builder.Default
    private Boolean failed = false;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;
}
