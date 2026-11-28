package com.orynx.orchestrator.outbox;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OrchestratorOutboxReplayAuditRepository extends JpaRepository<OrchestratorOutboxReplayAudit, Long> {

    List<OrchestratorOutboxReplayAudit> findByEventIdOrderByReplaySequenceAsc(String eventId);
}
