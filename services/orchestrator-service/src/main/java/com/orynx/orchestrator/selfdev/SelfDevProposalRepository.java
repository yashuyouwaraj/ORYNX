package com.orynx.orchestrator.selfdev;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SelfDevProposalRepository extends JpaRepository<SelfDevProposalEntity, Long> {
    Optional<SelfDevProposalEntity> findByProposalId(String proposalId);
    List<SelfDevProposalEntity> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
}
