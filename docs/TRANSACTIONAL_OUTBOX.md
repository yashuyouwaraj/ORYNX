# OrynX Transactional Outbox & Execution Control-Event Fencing (Step 33A)

## 1. Architecture Overview

Step 33A eliminates uncoordinated PostgreSQL-to-Kafka dual-writes for critical workflow lifecycle commands in `orchestrator-service` and hardens `execution-service` control-event consumers against cross-topic races and duplicate deliveries.

### Outbox-Backed Commands (`orchestrator-service`)
- `workflow-execution` (`WorkflowExecutionRequestEvent`) — `startWorkflow`, `resumeWorkflow`, `retryWorkflow`
- `workflow-cancelled` (`WorkflowCancelledEvent`) — `cancelWorkflow`
- `workflow-paused` (`WorkflowPausedEvent`) — `pauseWorkflow`
- `workflow-resumed` (`WorkflowResumedEvent`) — `resumeWorkflow`

Ephemeral STOMP WebSocket updates (`WorkflowEventPublisher`) and informational `workflow-created` events are deferred via `TransactionSynchronizationManager.afterCommit()` so clients never observe rolled-back transactions.

---

## 2. Delivery Guarantees

- **PostgreSQL -> Kafka:** **At-least-once delivery** via atomic business-state + outbox-row commit (`orchestrator_outbox_events`) and synchronous broker-confirmed relay publishing (`acks=all`, `send().get(timeout)`).
- **End-to-End State Transitions:** **Effectively-once domain state transitions** achieved by combining at-least-once delivery with generation-fenced consumers in `execution-service`.
- **Not claimed:** Distributed two-phase commit / exactly-once across PostgreSQL and Kafka.

---

## 3. Database Schema (Flyway `V2`)

Migration: `services/orchestrator-service/src/main/resources/db/migration/V2__add_orchestrator_outbox_events.sql`

- **`orchestrator_outbox_events`**: Exclusively owned by `orchestrator-service`, with `uk_orch_outbox_event_id (event_id)`, `chk_orch_outbox_status`, `chk_orch_outbox_attempts`, `chk_orch_outbox_replay_count`, and three PostgreSQL partial indexes:
  - `idx_orch_outbox_active_poll (status, next_attempt_at, id) WHERE status IN ('PENDING', 'RETRY_WAIT', 'CLAIMED')`
  - `idx_orch_outbox_aggregate_active (aggregate_id, id) WHERE status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT')`
  - `idx_orch_outbox_published_cleanup (published_at, id) WHERE status = 'PUBLISHED'`
- **`orchestrator_outbox_replay_audit`**: Append-only immutable audit log with `outbox_event_id REFERENCES orchestrator_outbox_events(id) ON DELETE SET NULL`, preserving replay provenance (`event_id`, `replay_sequence`, `replayed_at`, `initiated_by`, `reason`, `previous_status`, `resulting_status`) even after `PUBLISHED` retention cleanup.

All constraints, partial indexes, and `ON DELETE SET NULL` foreign keys are verified at startup by `OrchestratorSchemaInvariantVerifier`.

---

## 4. Outbox State Machine

- `PENDING -> CLAIMED`: Head-of-line claim (`FOR UPDATE OF o SKIP LOCKED` + per-aggregate `NOT EXISTS` guard).
- `CLAIMED -> PUBLISHED`: Synchronous Kafka broker acknowledgement + fenced finalize (`WHERE id = ? AND status = 'CLAIMED' AND locked_by = ?`).
- `CLAIMED -> RETRY_WAIT`: Retryable publish failure (`attempt_count < max_attempts`) with bounded jittered exponential backoff (`1s -> 60s`).
- `CLAIMED -> DEAD_LETTERED`: Attempts exhausted (`attempt_count >= max_attempts`) or non-retryable error (`JsonProcessingException`, `IllegalArgumentException`, `SerializationException`, `RecordTooLargeException`).
- `CLAIMED -> CLAIMED`: Expired-lease reclaim (`locked_until <= now`) after a relay crash.
- `DEAD_LETTERED -> PENDING`: Explicit atomic operator replay via `OutboxReplayService.replayDeadLetteredEvent(...)` with append-only audit entry.

---

## 5. Event Ordering & Relay Concurrency

- **Per-Workflow Head-of-Line Ordering:** The claim query enforces `NOT EXISTS (earlier row for same aggregate_id in ('PENDING', 'CLAIMED', 'RETRY_WAIT'))`. At most one row per `workflowId` is in-flight across all concurrent relays; retrying a row for workflow A never blocks workflow B; `DEAD_LETTERED` unblocks subsequent commands (e.g., cancellation).
- **Decoupled Short Transactions:** `Short Claim TX -> Lock-Free Sync Kafka Publish -> Fenced Finalize TX`. No PostgreSQL locks are held during Kafka network I/O.
- **Lease Budget Invariant:** `leaseDurationSeconds (60s) >= 2 × (batchSize (10) × sendTimeoutMs (3s))`.
- **Fail-Fast Batch Release:** On broker timeout/outage, remaining unprocessed rows in the claimed batch are immediately released back to `PENDING` without incrementing `attempt_count`.
- **Pre-Send Lease Guard:** Rows within `leaseSafetyMarginSeconds (5s)` of `locked_until` are skipped before send.

### Approved Configuration Defaults
| Property | Env Var | Default |
| :--- | :--- | :--- |
| `orynx.outbox.write-enabled` | `ORYNX_OUTBOX_WRITE_ENABLED` | `true` |
| `orynx.outbox.relay-enabled` | `ORYNX_OUTBOX_RELAY_ENABLED` | `true` |
| `orynx.outbox.relay.batch-size` | `ORYNX_OUTBOX_RELAY_BATCH_SIZE` | `10` |
| `orynx.outbox.relay.send-timeout-ms` | `ORYNX_OUTBOX_RELAY_SEND_TIMEOUT_MS` | `3000` |
| `orynx.outbox.relay.lease-duration-seconds` | `ORYNX_OUTBOX_RELAY_LEASE_DURATION_SECONDS` | `60` |
| `orynx.outbox.relay.lease-safety-margin-seconds` | `ORYNX_OUTBOX_RELAY_LEASE_SAFETY_MARGIN_SECONDS` | `5` |
| `orynx.outbox.relay.poll-interval-ms` | `ORYNX_OUTBOX_RELAY_POLL_INTERVAL_MS` | `1000` |
| `orynx.outbox.relay.max-batches-per-tick` | `ORYNX_OUTBOX_RELAY_MAX_BATCHES_PER_TICK` | `5` |
| `orynx.outbox.relay.max-attempts` | `ORYNX_OUTBOX_RELAY_MAX_ATTEMPTS` | `10` |
| `orynx.execution.control-events.allow-unversioned-legacy` | `ORYNX_EXECUTION_CONTROL_EVENTS_ALLOW_UNVERSIONED_LEGACY` | `false` |

---

## 6. Execution Control-Event Generation Fencing

- `WorkflowPausedEvent`, `WorkflowResumedEvent`, and `WorkflowCancelledEvent` carry mandatory positive `generation`.
- `ExecutionCoordinationService` enforces:
  - **Upsert-on-early-control** (`markPausedFenced` / `markCancelledFenced`): inserts a durable `PAUSED`/`CANCELLED` tombstone if a control event arrives before `workflow-execution`.
  - **Higher-generation lease preemption** (`doAcquireLease`): an authoritative `requestedGeneration > currentGeneration` preempts a stale active lease instead of being discarded as `DUPLICATE_ACTIVE`.
  - **Strict asymmetric fencing:** `markPausedFenced`/`markCancelledFenced` accept `gen >= currentGen`; `markResumedFenced` accepts ONLY `status == PAUSED && gen > currentGen`, rejecting stale same-generation resumes arriving after a subsequent pause.
- In-memory registries and `ActiveExecutionTracker` are mutated **only** when the durable coordination mutation applies (`applied == true`).
- Unversioned control events (`generation == null || <= 0`) are **fail-closed rejected** by default (`allow-unversioned-legacy=false`).

---

## 7. Metrics, Alerts & Retention

- **Micrometer Metrics:** `orynx.outbox.pending`, `orynx.outbox.dead_letter.count`, `orynx.outbox.published.total`, `orynx.outbox.retry.total`, `orynx.outbox.dead_letter.total`, `orynx.outbox.fenced_finalize.total`, `orynx.outbox.batch_released.total`, `orynx.outbox.replay.total`, `orynx.outbox.dispatch.latency`, plus `orynx.execution.control_events.rejected.unversioned` and `orynx.execution.control_events.fenced`.
- **Prometheus Alerts:** `OutboxDeadLetterEventsDetected`, `OutboxPendingBacklogHigh`, `OutboxRelayRetryRateElevated` in `monitoring/prometheus/rules/alert-rules.yml`.
- **Retention Cleanup:** `OutboxCleanupScheduler` deletes only `PUBLISHED` rows older than `7 days` in batches of `500`. `PENDING`, `CLAIMED`, `RETRY_WAIT`, and `DEAD_LETTERED` rows are never deleted automatically.

---

## 8. Operational Rollback (Step 33A -> Step 32)

Schema compatibility (`V2` is strictly additive) is **not** sufficient for safe rollback; follow the drain-first procedure in `docs/runbooks/OutboxDeadLetterAndLag.md`:
1. Set `ORYNX_OUTBOX_WRITE_ENABLED=false` while keeping `ORYNX_OUTBOX_RELAY_ENABLED=true` on Step 33A instances.
2. Drain active backlog (`PENDING`, `CLAIMED`, `RETRY_WAIT`) to `0`.
3. Stop Step 33A `orchestrator-service` gracefully and deploy Step 32 binaries (preserve outbox tables). If `execution-service` remains on Step 33A during Step 32 rollback, set `ORYNX_EXECUTION_CONTROL_EVENTS_ALLOW_UNVERSIONED_LEGACY=true` temporarily.
4. Before returning to Step 33A, reconcile any `DEAD_LETTERED` rows against current `workflows.status` and `workflow_executions.execution_generation`, re-enable `WRITE_ENABLED=true` + `RELAY_ENABLED=true`, and reset `ALLOW_UNVERSIONED_LEGACY=false`.

---

## 9. Execution-Service Transactional Outbox & Distributed Event Consistency (Step 33B)

Step 33B extends the transactional outbox guarantee symmetrically to `execution-service`:

- **Service-Owned Schema (`V2__add_execution_outbox_events.sql`):**
  - Adds `workflow_execution_coordination.outbox_sequence BIGINT NOT NULL DEFAULT 0` (mapped `insertable=false, updatable=false` on the JPA entity so JPA dirty-checking never overwrites atomic SQL increments).
  - Creates `execution_outbox_events` with `aggregate_sequence BIGINT NOT NULL`, `UNIQUE (event_id)`, `UNIQUE (aggregate_id, aggregate_sequence)`, strict `CHECK` constraints, and partial index `idx_exec_outbox_aggregate_blocking` covering `('PENDING', 'CLAIMED', 'RETRY_WAIT', 'DEAD_LETTERED')`.
  - Creates `execution_outbox_replay_audit` with `ON DELETE SET NULL` FK so immutable replay history survives `PUBLISHED` retention cleanup.
- **Serialized Per-Workflow Sequence Under Parallel DAG Execution:**
  - `ExecutionOutboxWriter.enqueue(...)` (`Propagation.MANDATORY`) atomically allocates `aggregate_sequence` via `UPDATE workflow_execution_coordination SET outbox_sequence = outbox_sequence + 1 WHERE workflow_id = :workflowId RETURNING outbox_sequence` (holding the row lock until commit/rollback so allocation order equals commit order with zero cross-workflow contention; falls back to `pg_advisory_xact_lock` when no coordination row exists).
- **Strict `DEAD_LETTERED` Head-of-Line Barrier:**
  - Unlike `orchestrator_outbox_events`, `ExecutionOutboxStore.claimNextBatch()` includes `DEAD_LETTERED` in the per-workflow `NOT EXISTS` barrier so a dead-lettered `task-completed` event blocks subsequent `workflow-completed` events for that same workflow until resolved/replayed, while unrelated workflows proceed independently.
- **Atomic Co-Commit Boundaries:**
  - `TaskCheckpointService.markTaskRunning` / `markTaskTerminal` (`REQUIRES_NEW` + insert-race retry; suppressed regressions return `false` and enqueue zero duplicate rows).
  - `ExecutionCoordinationService.markCompleted` / `markPaused` / `reclaimForRecovery` (`@Transactional`; fenced workers throw `StaleWorkerExecutionException` before enqueueing).
- **Orchestrator Cross-Topic Race Tolerance:**
  - `ExecutionEventConsumer.consumeTaskCompleted()` settles `PENDING`/`RUNNING` tasks for exact matching-generation (`event.generation == execution.executionGeneration`) events even if `workflow-completed` arrived first on its separate topic, while strictly rejecting `CANCELLED` workflows, stale generations, and unversioned events against terminal workflows.
- **Mixed-Version Deployment & Fail-Closed Drain / Rollback Protocol:**
  1. Deploy Step 33B `orchestrator-service` first (backward-compatible with Step 33A `execution-service`), then Step 33B `execution-service` (Flyway V2 is purely additive).
  2. **Fail-Closed Drain Mode (`ORYNX_EXECUTION_OUTBOX_WRITE_ENABLED=false` + `ORYNX_EXECUTION_OUTBOX_RELAY_ENABLED=true`):** Disabling outbox writes NEVER falls back to direct asynchronous Kafka publishing. Instead, `execution-service` enters fail-closed drain mode: `ExecutionRequestConsumer` does not auto-start (`autoStartup=${orynx.execution.outbox.write-enabled:true}`) and rejects intake without acknowledging offsets, `ExecutionRecoveryScanner` pauses abandoned-execution recovery, and `ExecutionOutboxWriter.enqueue()` throws `ExecutionOutboxDisabledException` inside any attempted state transaction (rolling back both DB state and outbox atomically). This eliminates dual-write event loss and guarantees zero bypass of unresolved/dead-lettered per-workflow outbox barriers while `ExecutionOutboxRelay` drains existing rows to `0`.
  3. To safely roll back Step 33B `execution-service` to Step 33A: switch `execution-service` to fail-closed drain mode (`WRITE_ENABLED=false`, `RELAY_ENABLED=true`), wait until `SELECT COUNT(*) FROM execution_outbox_events WHERE status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT')` reaches `0`, reconcile any `DEAD_LETTERED` rows via `ExecutionOutboxReplayService`, stop Step 33B instances, and deploy Step 33A binaries while retaining the V2 tables.

---

## 10. Admin-Secured Outbox Operations & Audited Replay Control Plane (Step 34)

Both transactional outboxes expose an `ADMIN`-only operational control plane through `gateway-service` (with defense-in-depth JWT signature, expiration, and `ADMIN` role verification at **both** Gateway and downstream services):

| Service | Base Route | Endpoints |
|---|---|---|
| `orchestrator-service` | `/api/v1/admin/outbox/orchestrator` | `GET /summary`, `GET /events`, `GET /events/{eventId}/replay-audit`, `POST /events/{eventId}/replay` |
| `execution-service` | `/api/v1/admin/outbox/execution` | `GET /summary`, `GET /events`, `GET /events/{eventId}/replay-audit`, `POST /events/{eventId}/replay` |

- **Security & Redaction:** Missing/invalid/expired JWTs return `401 Unauthorized`; valid non-`ADMIN` (`USER`) JWTs return `403 Forbidden`. Unverified identity headers (`X-User-Id`, `X-Role`) and caller-supplied `initiatedBy` fields are never trusted; `initiatedBy` is derived exclusively from the cryptographically verified `ADMIN` JWT principal. Raw `payload_json` and `headers_json` are never returned by inspection DTOs, and `lastError` is redacted.
- **Bounded Inspection & Single-Event Replay:** `GET /events` enforces bounded pagination (`max size = 100`) and optional filters (`status`, `topic`, `aggregateId`, `eventType`). `POST /events/{eventId}/replay` accepts `{ "reason": "..." }` (non-blank, max 512 chars) and delegates atomically to `OutboxReplayService` / `ExecutionOutboxReplayService` (`200 OK`, `400 Bad Request`, `404 Not Found`, `409 Conflict` when event is not `DEAD_LETTERED`). Bulk replay and arbitrary payload/status mutation are intentionally prohibited.
