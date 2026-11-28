package com.orynx.execution.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ExecutionOutboxRepository
        extends JpaRepository<ExecutionOutboxEvent, Long>, JpaSpecificationExecutor<ExecutionOutboxEvent> {

    Optional<ExecutionOutboxEvent> findByEventId(String eventId);

    boolean existsByEventId(String eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM ExecutionOutboxEvent o WHERE o.eventId = :eventId")
    Optional<ExecutionOutboxEvent> findByEventIdForUpdate(@Param("eventId") String eventId);

    List<ExecutionOutboxEvent> findByAggregateIdOrderByAggregateSequenceAsc(String aggregateId);

    long countByStatus(ExecutionOutboxStatus status);

    long countByStatusIn(List<ExecutionOutboxStatus> statuses);

    @Query("SELECT MIN(o.createdAt) FROM ExecutionOutboxEvent o WHERE o.status IN (:statuses)")
    Instant findOldestCreatedAtByStatusIn(@Param("statuses") List<ExecutionOutboxStatus> statuses);
}
