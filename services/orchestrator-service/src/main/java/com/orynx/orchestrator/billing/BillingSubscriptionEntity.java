package com.orynx.orchestrator.billing;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "billing_subscriptions",
        uniqueConstraints = @UniqueConstraint(name = "uk_billing_sub_org", columnNames = {"org_ref_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BillingSubscriptionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_ref_id", nullable = false, updatable = false)
    private Long orgRefId;

    @Column(name = "plan_code", nullable = false, length = 32)
    private String planCode;

    @Column(name = "provider", nullable = false, length = 24)
    private String provider;

    @Column(name = "external_sub_id", length = 128)
    private String externalSubId;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "monthly_mission_quota", nullable = false)
    private int monthlyMissionQuota;

    @Column(name = "monthly_token_quota", nullable = false)
    private long monthlyTokenQuota;

    @Column(name = "missions_used", nullable = false)
    private int missionsUsed;

    @Column(name = "tokens_used", nullable = false)
    private long tokensUsed;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
