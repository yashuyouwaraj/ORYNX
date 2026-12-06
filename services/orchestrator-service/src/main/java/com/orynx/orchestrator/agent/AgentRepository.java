package com.orynx.orchestrator.agent;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AgentRepository extends JpaRepository<Agent, Long> {

    Optional<Agent> findByIdAndUserId(Long id, Long userId);

    Optional<Agent> findByUserIdAndAgentKey(Long userId, String agentKey);

    boolean existsByUserIdAndAgentKey(Long userId, String agentKey);

    Page<Agent> findByUserId(Long userId, Pageable pageable);

    Page<Agent> findByUserIdAndStatus(Long userId, AgentStatus status, Pageable pageable);

    List<Agent> findByUserIdAndAgentKeyIn(Long userId, Collection<String> agentKeys);
}
