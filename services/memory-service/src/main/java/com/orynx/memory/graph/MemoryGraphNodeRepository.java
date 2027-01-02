package com.orynx.memory.graph;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MemoryGraphNodeRepository extends JpaRepository<MemoryGraphNodeEntity, Long> {
    Optional<MemoryGraphNodeEntity> findByNodeId(String nodeId);
    List<MemoryGraphNodeEntity> findByUserIdOrderByUpdatedAtDescIdDesc(Long userId);
    List<MemoryGraphNodeEntity> findByUserIdAndOrgRefIdOrderByUpdatedAtDescIdDesc(Long userId, Long orgRefId);
}
