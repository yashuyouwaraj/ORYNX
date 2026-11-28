package com.orynx.orchestrator.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OrchestratorOutboxRepository
        extends JpaRepository<OrchestratorOutboxEvent, Long>, JpaSpecificationExecutor<OrchestratorOutboxEvent> {

    Optional<OrchestratorOutboxEvent> findByEventId(String eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OrchestratorOutboxEvent o WHERE o.eventId = :eventId")
    Optional<OrchestratorOutboxEvent> findByEventIdForUpdate(@Param("eventId") String eventId);

    List<OrchestratorOutboxEvent> findByAggregateIdOrderByIdAsc(String aggregateId);

    long countByStatus(OutboxEventStatus status);

    long countByStatusIn(List<OutboxEventStatus> statuses);

    @Query("SELECT MIN(o.createdAt) FROM OrchestratorOutboxEvent o WHERE o.status IN (:statuses)")
    Instant findOldestCreatedAtByStatusIn(@Param("statuses") List<OutboxEventStatus> statuses);
}
