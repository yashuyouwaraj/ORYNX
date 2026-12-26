package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface EnterpriseAuditEventRepository extends JpaRepository<EnterpriseAuditEventEntity, Long> {
    List<EnterpriseAuditEventEntity> findByOrgRefIdOrderByCreatedAtDescIdDesc(Long orgRefId);
}
