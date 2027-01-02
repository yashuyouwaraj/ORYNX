package com.orynx.memory.graph;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MemoryGraphEdgeRepository extends JpaRepository<MemoryGraphEdgeEntity, Long> {
    Optional<MemoryGraphEdgeEntity> findByEdgeId(String edgeId);
    List<MemoryGraphEdgeEntity> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    List<MemoryGraphEdgeEntity> findByUserIdAndOrgRefIdOrderByCreatedAtDescIdDesc(Long userId, Long orgRefId);
}
