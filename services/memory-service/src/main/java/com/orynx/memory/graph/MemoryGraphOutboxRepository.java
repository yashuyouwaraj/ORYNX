package com.orynx.memory.graph;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MemoryGraphOutboxRepository extends JpaRepository<MemoryGraphOutboxEntity, Long> {
    List<MemoryGraphOutboxEntity> findTop50ByStatusOrderByCreatedAtAsc(String status);
}
