package com.orynx.orchestrator.ai.kernel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AgentEvolutionMetricRepository extends JpaRepository<AgentEvolutionMetricEntity, Long> {
    Optional<AgentEvolutionMetricEntity> findByUserIdAndAgentKey(Long userId, String agentKey);
}
