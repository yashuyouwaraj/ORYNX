package com.orynx.orchestrator.agent;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AgentMessageRepository extends JpaRepository<AgentMessage, Long> {

    List<AgentMessage> findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(
            Long executionId, Long workflowId, Long userId);

    Optional<AgentMessage> findByIdempotencyKey(String idempotencyKey);

    /**
     * Atomically and idempotently inserts a durable agent handoff message inside the caller's
     * transaction without aborting the PostgreSQL transaction on duplicate task-completed delivery.
     *
     * @return 1 if inserted, 0 if an identical {@code idempotency_key} already existed
     */
    @Modifying
    @Query(value = """
            INSERT INTO agent_messages (
                user_id, workflow_id, execution_id, generation,
                from_agent_key, to_agent_key, source_task_key, target_task_key,
                message_type, payload_json, correlation_id, idempotency_key, created_at
            ) VALUES (
                :userId, :workflowId, :executionId, :generation,
                :fromAgentKey, :toAgentKey, :sourceTaskKey, :targetTaskKey,
                :messageType, :payloadJson, :correlationId, :idempotencyKey, :createdAt
            )
            ON CONFLICT (idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("userId") Long userId,
            @Param("workflowId") Long workflowId,
            @Param("executionId") Long executionId,
            @Param("generation") Long generation,
            @Param("fromAgentKey") String fromAgentKey,
            @Param("toAgentKey") String toAgentKey,
            @Param("sourceTaskKey") String sourceTaskKey,
            @Param("targetTaskKey") String targetTaskKey,
            @Param("messageType") String messageType,
            @Param("payloadJson") String payloadJson,
            @Param("correlationId") String correlationId,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("createdAt") long createdAt
    );
}
