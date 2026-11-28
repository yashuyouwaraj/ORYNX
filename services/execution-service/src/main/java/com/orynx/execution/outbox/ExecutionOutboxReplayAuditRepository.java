package com.orynx.execution.outbox;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ExecutionOutboxReplayAuditRepository extends JpaRepository<ExecutionOutboxReplayAudit, Long> {

    List<ExecutionOutboxReplayAudit> findByEventIdOrderByReplaySequenceAsc(String eventId);
}
