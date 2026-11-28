# Runbook: Outbox Dead-Letter, Backlog Lag & Safe Rollback (Steps 33A & 33B)

## 1. What the Alert Means
One of the transactional outbox alerts (`orchestrator-service` or `execution-service`) has fired:
- `OutboxDeadLetterEventsDetected` / `ExecutionOutboxDeadLetterEventsDetected` (`critical`): One or more `orchestrator_outbox_events` or `execution_outbox_events` rows entered `DEAD_LETTERED` after exhausting retries or encountering a non-retryable serialization/contract error. Note: in `execution-service`, a `DEAD_LETTERED` row blocks subsequent `aggregate_sequence` events for the same workflow until resolved/replayed.
- `OutboxPendingBacklogHigh` / `ExecutionOutboxPendingBacklogHigh` (`warning`): Active (`PENDING`, `CLAIMED`, `RETRY_WAIT`) outbox backlog has exceeded 100 events for more than 3 minutes.
- `OutboxRelayRetryRateElevated` / `ExecutionOutboxRelayRetryRateElevated` (`warning`): Sustained relay publish retries (`> 0.5/s` over 5m), typically indicating Kafka broker degradation or connectivity issues.

## 2. User / Business Impact
Workflow lifecycle commands (`workflow-execution`, `workflow-paused`, `workflow-resumed`, `workflow-cancelled`) are durably committed in PostgreSQL and will not be lost, but delivery to `execution-service` is delayed (or halted for `DEAD_LETTERED` events) until the underlying broker/payload fault is resolved.

## 3. Initial Investigation Steps
1. Check Kafka broker health (`docs/runbooks/KafkaUnavailable.md`) and PostgreSQL health (`docs/runbooks/PostgreSQLUnavailable.md`).
2. Inspect the `orchestrator_outbox_events` status distribution and `DEAD_LETTERED` rows in PostgreSQL.
3. Inspect `orchestrator-service` logs for `Outbox event id=... moved to DEAD_LETTERED` or `Fail-fast batch abort`.

## 4. Useful Commands
```sql
-- Outbox status distribution
SELECT status, topic, COUNT(*) AS cnt, MIN(created_at) AS oldest
FROM orchestrator_outbox_events
GROUP BY status, topic
ORDER BY status, topic;

-- Inspect DEAD_LETTERED events
SELECT id, event_id, aggregate_id AS workflow_id, event_type, topic,
       attempt_count, max_attempts, replay_count, last_error, updated_at
FROM orchestrator_outbox_events
WHERE status = 'DEAD_LETTERED'
ORDER BY updated_at DESC
LIMIT 50;

-- Inspect immutable replay audit trail
SELECT replay_sequence, replayed_at, initiated_by, reason, previous_status, resulting_status
FROM orchestrator_outbox_replay_audit
WHERE event_id = '<event_id>'
ORDER BY replay_sequence ASC;
```

## 5. Relevant Grafana Dashboards
- `OrynX Platform Overview` (`orynx-platform-overview.json`)
- `OrynX Workflow Execution` (`orynx-workflow-execution.json`)
- `OrynX Kafka Messaging` (`orynx-kafka-messaging.json`)

## 6. Relevant Prometheus Queries
```promql
orynx_outbox_pending{service="orchestrator-service"}
orynx_outbox_dead_letter_count{service="orchestrator-service"}
sum by (topic) (rate(orynx_outbox_retry_total{service="orchestrator-service"}[5m]))
sum by (topic) (rate(orynx_outbox_published_total{service="orchestrator-service"}[5m]))
```

## 7. Likely Root Causes
1. Kafka broker outage, leader election stall, or network partition between `orchestrator-service` and Kafka.
2. Relay disabled (`ORYNX_OUTBOX_RELAY_ENABLED=false`) or saturated during a traffic spike.
3. Non-retryable payload/schema defect or oversized record (`RecordTooLargeException`).

## 8. Safe Recovery Actions
### A. Dead-Lettered Event Replay
1. Verify the target workflow's current `workflows.status` and `workflow_executions.execution_generation` before replaying.
2. Replay valid `DEAD_LETTERED` rows atomically through `OutboxReplayService.replayDeadLetteredEvent(eventId, initiatedBy, reason)` so `replay_count` increments and `orchestrator_outbox_replay_audit` records immutable provenance.

### B. Safe Operational Rollback
- **Step 33A (`orchestrator-service`) -> Step 32:** Set `ORYNX_OUTBOX_WRITE_ENABLED=false` while keeping `ORYNX_OUTBOX_RELAY_ENABLED=true`, wait until `SELECT COUNT(*) FROM orchestrator_outbox_events WHERE status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT')` equals `0`, then deploy Step 32 (`2f89794`), retaining the outbox tables. If `execution-service` remains on Step 33A/33B, temporarily set `ORYNX_EXECUTION_CONTROL_EVENTS_ALLOW_UNVERSIONED_LEGACY=true`.
- **Step 33B (`execution-service`) -> Step 33A (Fail-Closed Drain Mode):** Set `ORYNX_EXECUTION_OUTBOX_WRITE_ENABLED=false` while keeping `ORYNX_EXECUTION_OUTBOX_RELAY_ENABLED=true`. In drain mode, `execution-service` refuses new workflow intake (`workflow-execution` consumer does not auto-start and rejects intake without acking offsets), pauses `ExecutionRecoveryScanner`, and fails closed (`ExecutionOutboxDisabledException`) on any attempted checkpoint/coordination event write — **never** falling back to direct Kafka publishing or bypassing unresolved/dead-lettered outbox barriers. Wait until `SELECT COUNT(*) FROM execution_outbox_events WHERE status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT')` equals `0`, reconcile any `DEAD_LETTERED` rows in `execution_outbox_events` via `ExecutionOutboxReplayService.replayDeadLetteredEvent(...)`, then stop Step 33B and deploy Step 33A binaries while retaining `execution_outbox_events`, `execution_outbox_replay_audit`, and `workflow_execution_coordination.outbox_sequence`.

## 9. Escalation Criteria
Escalate to the platform on-call engineer if:
- `OutboxDeadLetterEventsDetected` persists for > 15 minutes with non-retryable errors.
- `OutboxPendingBacklogHigh` continues growing after Kafka is confirmed healthy.

## 10. Verification After Recovery
1. Confirm `orynx_outbox_dead_letter_count{service="orchestrator-service"} == 0` and `orynx_outbox_pending` returns to baseline (`< 10`).
2. Confirm `orynx_outbox_published_total` is increasing and newly started/paused/resumed/cancelled workflows reach `execution-service` cleanly.
3. Confirm replay audit entries exist in `orchestrator_outbox_replay_audit` for every manually replayed event.
