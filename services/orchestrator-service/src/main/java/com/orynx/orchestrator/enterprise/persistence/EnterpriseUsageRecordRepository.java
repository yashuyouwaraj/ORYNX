package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface EnterpriseUsageRecordRepository extends JpaRepository<EnterpriseUsageRecordEntity, Long> {
    Optional<EnterpriseUsageRecordEntity> findByIdempotencyKey(String idempotencyKey);
    List<EnterpriseUsageRecordEntity> findByOrgRefIdOrderByCreatedAtDesc(Long orgRefId);

    @Modifying
    @Query(value = """
            INSERT INTO enterprise_usage_records (
                idempotency_key, org_ref_id, workspace_key, user_id,
                source_type, provider, model_id, prompt_tokens, completion_tokens,
                estimated_cost_usd, failed, created_at
            ) VALUES (
                :idempotencyKey, :orgRefId, :workspaceKey, :userId,
                :sourceType, :provider, :modelId, :promptTokens, :completionTokens,
                :estimatedCostUsd, :failed, :createdAt
            )
            ON CONFLICT (idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("idempotencyKey") String idempotencyKey,
            @Param("orgRefId") Long orgRefId,
            @Param("workspaceKey") String workspaceKey,
            @Param("userId") Long userId,
            @Param("sourceType") String sourceType,
            @Param("provider") String provider,
            @Param("modelId") String modelId,
            @Param("promptTokens") Integer promptTokens,
            @Param("completionTokens") Integer completionTokens,
            @Param("estimatedCostUsd") Double estimatedCostUsd,
            @Param("failed") boolean failed,
            @Param("createdAt") long createdAt
    );
}
