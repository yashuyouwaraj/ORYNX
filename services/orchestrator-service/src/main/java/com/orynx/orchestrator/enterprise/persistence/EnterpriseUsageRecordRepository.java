package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface EnterpriseUsageRecordRepository extends JpaRepository<EnterpriseUsageRecordEntity, Long> {
    Optional<EnterpriseUsageRecordEntity> findByIdempotencyKey(String idempotencyKey);
    List<EnterpriseUsageRecordEntity> findByOrgRefIdOrderByCreatedAtDesc(Long orgRefId);
}
