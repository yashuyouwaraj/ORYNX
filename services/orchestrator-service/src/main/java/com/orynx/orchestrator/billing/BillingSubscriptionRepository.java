package com.orynx.orchestrator.billing;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface BillingSubscriptionRepository extends JpaRepository<BillingSubscriptionEntity, Long> {

    Optional<BillingSubscriptionEntity> findByOrgRefId(Long orgRefId);

    /**
     * Multi-instance safe atomic quota consumption directly in PostgreSQL.
     */
    @Modifying
    @Query("""
            UPDATE BillingSubscriptionEntity b
               SET b.missionsUsed = b.missionsUsed + :missionDelta,
                   b.tokensUsed = b.tokensUsed + :tokenDelta,
                   b.updatedAt = :now,
                   b.version = b.version + 1
             WHERE b.orgRefId = :orgRefId
               AND b.status IN ('ACTIVE', 'TRIALING')
               AND (b.missionsUsed + :missionDelta) <= b.monthlyMissionQuota
               AND (b.tokensUsed + :tokenDelta) <= b.monthlyTokenQuota
            """)
    int tryConsumeQuota(
            @Param("orgRefId") Long orgRefId,
            @Param("missionDelta") int missionDelta,
            @Param("tokenDelta") long tokenDelta,
            @Param("now") long now
    );
}
