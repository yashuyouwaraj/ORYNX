# M0 / Slice 1C — Trigger Dispatch Durability & Provenance Report

**Scope:** orchestrator-service only. No second execution engine, no new service, no changes to execution-service runtime ownership, no Flyway history rewriting.
**Branch / HEAD at start:** `main` / `5b131ea9134088a312e0f0f77c159657268618cd` (matched expected).
**Migration:** additive `V18__add_trigger_dispatch_durability.sql` only.
**Status:** VERIFIED COMPLETE — implementation, focused crash-recovery verification, regression verification, independent review, and the final hardening pass (§14: nullable-user idempotency, worker fencing, migration safety) all pass. Reviewer had no blocker/critical findings; all HIGH/MEDIUM findings were fixed and re-tested.

---

## 1. Architecture and implementation summary

M0 closes the two crash windows identified in `docs/PHASE1_AUTOMATION_INTEGRATION_AUDIT.md` (F1 webhook, F2 schedule) without introducing a parallel execution path. Both triggers continue to call the existing `WorkflowService.startExecutionInternal(...)` lifecycle, which owns validation, version selection, idempotency lookup, execution row creation, admission and outbox emission.

Ownership preserved:

| Component | Owns |
|---|---|
| `orchestrator-service` | trigger configuration, delivery records, claims/dispatch decisions, execution creation requests, provenance |
| `execution-service` | DAG runtime, workers/handlers, runtime leases/checkpoints, retries/timeouts, transactional outbox delivery |
| `gateway-service` | external routing and authentication |

New orchestrator components:

- `webhook/WebhookDeliveryStore` — PostgreSQL claim/lease/attempt/fencing store, mirroring the proven `FormSubmissionStore` pattern.
- `webhook/WebhookDeliveryDispatcher` — claims a delivery, calls the idempotent workflow path, and applies fenced completion/retry/failure.
- `webhook/WebhookDeliveryPoller` — `@Scheduled` recovery loop (default 2 s, `orynx.webhooks.poller.enabled`).
- `schedule/ScheduleExecutionStore` — expired-lease recovery and fenced schedule-execution transitions.
- `DurableScheduleDispatcher.recoverOrphanedDispatches(...)` — recovery pass invoked after each normal schedule poll.
- `WorkflowService.startTriggeredExecution(...)` — single provenance-aware entry point used by all triggers.

Webhook ingress remains synchronously dispatched (same 202 success contract); the poller is the safety net when the request thread dies or a transient failure schedules a retry.

## 2. V18 migration details

File: `services/orchestrator-service/src/main/resources/db/migration/V18__add_trigger_dispatch_durability.sql`

`webhook_deliveries` (all additive; nullable or defaulted so existing rows are valid):

| Column | Type / default |
|---|---|
| `payload_json` | `TEXT` (nullable for pre-V18 rows) |
| `attempt_count` | `INTEGER NOT NULL DEFAULT 0` |
| `max_attempts` | `INTEGER NOT NULL DEFAULT 5` |
| `next_attempt_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` |
| `locked_by` | `VARCHAR(128)` |
| `locked_until` | `TIMESTAMPTZ` |
| `dispatched_at` | `TIMESTAMPTZ` |
| `updated_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` |

Constraints/indexes:

- `chk_webhook_delivery_status` recreated with `ACCEPTED, CLAIMED, DISPATCHED, DUPLICATE, FAILED, REJECTED` (drop/add in the same migration; no rows are rewritten).
- `chk_webhook_delivery_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)`.
- `idx_webhook_deliveries_active_poll ON (status, next_attempt_at, id) WHERE status IN ('ACCEPTED','CLAIMED')`.

`schedule_executions`:

| Column | Type / default |
|---|---|
| `dispatch_lease_until` | `BIGINT` epoch millis, nullable for legacy rows |
| `dispatch_claim_token` | `VARCHAR(64)` |
| `attempt_count` | `INTEGER NOT NULL DEFAULT 0` |
| `max_attempts` | `INTEGER NOT NULL DEFAULT 5` |

- `chk_sched_exec_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)`.
- `idx_sched_exec_lease ON (dispatch_status, dispatch_lease_until, id) WHERE dispatch_status = 'CLAIMED'`.

No table/column is dropped, no data is rewritten, no old migration is modified, and no Flyway repair/baseline is used. Existing `uk_sched_exec_logical_key` remains the durable duplicate guard.

## 3. Webhook recovery state machine

Stored statuses: `ACCEPTED` (durable pending/retry-wait), `CLAIMED` (leased worker), `DISPATCHED`, `FAILED`. `DUPLICATE`/`REJECTED` remain response/audit semantics; `DUPLICATE` is never written over an existing delivery.

```
ingress validated
   └─ INSERT ACCEPTED (payload_json, next_attempt_at=now)         [own TX]
        └─ claimById / claimBatch
             ├─ already CLAIMED & lease valid → skip (SKIP LOCKED / not eligible)
             └─ UPDATE → CLAIMED, locked_by=worker, locked_until=now+lease
                  (attempt_count++ only when reclaiming an expired CLAIMED row)
                  └─ startTriggeredExecution(key=webhook:{triggerId}:{sha256(deliveryId)[0:32]},
                                             triggerSource=WEBHOOK)
                       ├─ success → fenced UPDATE WHERE status='CLAIMED' AND locked_by=worker
                       │              → DISPATCHED, execution_id, dispatched_at
                       ├─ permanent (not found / disabled / invalid payload / illegal argument)
                       │              → fenced FAILED (sanitized reason)
                       └─ transient (DB/network/optimistic lock), attempts left
                                      → fenced ACCEPTED, next_attempt_at=now+exponential backoff
                                      → poller retries
                         transient, attempts exhausted
                                      → fenced FAILED
```

- Claim eligibility: `(status='ACCEPTED' AND next_attempt_at<=now) OR (status='CLAIMED' AND locked_until<=now AND attempt_count+1<max_attempts)`.
- `attempt_count` counts claim attempts: it increments on every successful claim (the first claim sets it to 1). The dispatcher writes `rec.attemptCount()` as the attempt number on failure, so counts are not double-incremented.
- Expired claims with no attempts left are moved to `FAILED` before the claim query runs.
- Every terminal/retry transition is fenced by `status='CLAIMED' AND locked_by=:workerId`; a stale worker's `markDispatched` affects 0 rows and cannot overwrite a newer claim.
- Permanent state conflicts (`IllegalStateException` for max-concurrency/state) keep the pre-M0 terminal contract; other runtime failures are retryable.
- If synchronous dispatch loses the claim race to the poller, `dispatchById` reads the durable delivery state and returns its actual outcome (`DISPATCHED` + execution id, `ACCEPTED`, or the terminal failure) instead of a spurious `409`.
- On a terminal `FAILED`, the original terminal exception is rethrown so the HTTP status and message contract match pre-M0 behavior.
- `failure_reason` is newline-stripped and truncated to 500 chars; signing secrets are never stored (only the validated payload and delivery identity).

## 4. Schedule recovery state machine

Normal path (unchanged identity):

```
poll: claim workflow_schedules (claim_token, claim_expires_at) [SKIP LOCKED]
  └─ TX1 plan (fence + missed-fire policy + slots)
       └─ TX2 reserve schedule_executions CLAIMED
              (logical_dispatch_key = scheduleId:fireAtMs, dispatch_claim_token, dispatch_lease_until)
            └─ TX3 startTriggeredExecution(key=schedule:{scheduleId}:{fireAt},
                                           triggerSource=SCHEDULE, pinned/current version at fire time)
                 └─ TX4 fenced finalize WHERE dispatch_status='CLAIMED' AND token matches
                      └─ TX5 advance next_fire_at + clear schedule claim
```

Recovery path:

```
every poll (after normal dispatch):
  recoverExpiredClaims(now):
    rows CLAIMED AND (dispatch_lease_until IS NULL OR <= now)
      ├─ attempt+1 >= max_attempts → FAILED, reason recorded, no claim
      └─ else → new dispatch_claim_token + lease, attempt_count++
  for each recovered row:
    load schedule/workflow; if missing → fenced FAIL, advance next fire where possible
    startTriggeredExecution(same schedule:{scheduleId}:{fireAt}, SCHEDULE)
      ├─ success → fenced DISPATCHED + execution_id; advance next_fire_at if still at that fire
      ├─ overlap conflict → fenced SKIPPED_CONCURRENCY; advance
      ├─ transient with attempts left → fenced retry (new lease/backoff)
      └─ permanent/exhausted → fenced FAILED; advance
```

Normal dispatch applies the same retry rule: a first transient `startTriggeredExecution` failure calls `fenceRetry` (row stays `CLAIMED` with a new lease/backoff) and the dispatcher returns `NO_ADVANCE_RETRY`; TX5 is skipped, so `next_fire_at` remains on the uncompleted fire. `fenceFail` (terminal) is used only for permanent errors or attempt exhaustion. This prevents a first transient error from silently consuming the fire.

Crash-after-TX4-before-TX5 is handled by the normal poll's duplicate branch: if the existing `schedule_executions` row for the logical key is already terminal, the schedule advances without creating a second execution. A still-`CLAIMED` row is left to lease recovery.

Scheduling semantics preserved: same `logical_dispatch_key`, same cron/timezone calculation, same pinned-version/current-version-at-fire-time rules, same missed-fire policies, same concurrency policies. `next_fire_at` is advanced only after a terminal outcome, and every terminal outcome leaves a `schedule_executions` audit row.

## 5. Crash-window analysis

### Webhook

| Window | Recovery |
|---|---|
| After `ACCEPTED` insert, before claim | Poller/replay claims it; execution created once. |
| After claim, before execution creation | Lease expires; reclaim increments attempt and dispatches the same key. |
| After execution creation, before `DISPATCHED` | Reclaim reuses the existing execution via the V15 partial unique index / idempotent path, then marks `DISPATCHED`. |
| After `DISPATCHED`, before HTTP response | Provider retry finds the existing row → `DUPLICATE` + original `executionId`. |
| Stale worker completes after reclaim | Fenced `locked_by` update affects 0 rows; the newer claim owns the state. Stale execution, if created, is the same idempotent execution. |
| Repeated transient failure | Bounded `max_attempts`, exponential backoff, terminal `FAILED`; replay of a `FAILED` delivery remains `409`. |
| Process restart | Durable rows + poller; no in-memory state required. |

### Schedule

| Window | Recovery |
|---|---|
| After schedule claim, before TX2 | Claim lease expires; next poll reclaims the same `next_fire_at`/slot. |
| After TX2 `CLAIMED`, before TX3 | Orphan recovery after `dispatch_lease_until`; same logical key. |
| Transient dispatch failure, attempts left | `fenceRetry` keeps the row `CLAIMED` with a new lease and blocks `next_fire_at` advancement; recovery retries the same slot. |
| Permanent/exhausted failure | Fenced `FAILED` with reason, then next fire advances so the schedule is not wedged. |
| After TX3 execution creation, before TX4 | Recovery calls the same `schedule:{id}:{fireAt}` key; the existing execution is reused, then fenced finalize. |
| After TX4 `DISPATCHED`, before TX5 advance | Next poll sees terminal logical-key row and advances `next_fire_at` without a new execution. |
| After TX5 advance | Same transaction clears the claim; no partial state. |
| Stale worker after lease takeover | Fenced token mismatch → no finalize/retry/fail overwrite. |
| Concurrent pollers | `FOR UPDATE SKIP LOCKED` on schedules + unique `uk_sched_exec_logical_key` + fenced row updates. |
| Attempt exhaustion | Row becomes `FAILED` with reason; next fire advances so the schedule cannot wedge on one lost slot. |

## 6. Idempotency and fencing guarantees

- Webhook key: `webhook:{triggerId}:{first 32 hex chars of SHA-256(deliveryId)}` — deterministic, stable, <= 128 chars, matches `ExecutionIdempotencyKeyValidator` charset `^[A-Za-z0-9._:/-]{1,128}$`.
- Schedule key: `schedule:{scheduleId}:{scheduledFireAt epoch millis}` — reuses the existing logical dispatch identity; <= 128 chars for realistic IDs/timestamps.
- `workflow_executions` uniqueness remains `(workflow_id, user_id, idempotency_key)` via V15 partial unique index. A crash after execution creation returns the existing row instead of inserting another.
- Webhook fencing key: `locked_by` + `status='CLAIMED'`.
- Schedule fencing key: `dispatch_claim_token` + `status='CLAIMED'`; schedule-level claim uses `claim_token` + `schedule_generation`.
- Fenced updates return a boolean/row count; losers log and never overwrite.

## 7. Trigger provenance contract

Canonical persisted `workflow_executions.trigger_source` values:

| Source | Constant | Additional metadata in execution input |
|---|---|---|
| Manual API | `MANUAL` | — |
| Cron/durable schedule | `SCHEDULE` | `_trigger.source=SCHEDULE`, `triggerId=scheduleId`, `externalId=fireAt` |
| Legacy one-shot `scheduledAt` | `SCHEDULE` | — (retains existing behavior; no delivery identity) |
| Webhook | `WEBHOOK` | `_trigger.source=WEBHOOK`, `triggerId=webhookTriggerId`, `externalId=deliveryId` |
| Form | `FORM_SUBMISSION` | `_trigger.source=FORM_SUBMISSION`, `formKey`, `triggerId`, `externalId=submissionKey` |
| Workflow chain | `WORKFLOW_CHAIN` | existing chain metadata unchanged |

- Provenance is written in the same transaction that creates the execution (`WorkflowExecution.builder().triggerSource(...)`).
- Retries/recovery re-enter `startTriggeredExecution` with the same source, and a recovered execution reuses the existing row, so original provenance is retained.
- Historical rows with `NULL` or legacy values remain readable; no backfill or destructive update.
- `WorkflowExecutionResponse` already exposes `triggerSource`; no duplicate lifecycle ownership was added.
- Webhook/form payload metadata is merged, never replaced: provider payload is preserved and `_trigger` is added only if absent.

## 8. Schema verifier changes

`OrchestratorSchemaInvariantVerifier` now verifies:

- Required tables: `form_triggers`, `form_submissions`, `workflow_chain_dispatches` added to the authoritative identity list.
- Unique constraints: `uk_form_triggers_key`, `uk_form_submissions_idemp`, `uk_wf_chain_dispatch_parent_child`, `uk_wf_chain_dispatch_idem_key`.
- Check constraints: form submission status/attempts; chain status (`PENDING,CLAIMED,RETRY_WAIT,DISPATCHED,FAILED,SKIPPED`)/attempts/depth; webhook status now includes `CLAIMED`; webhook attempts; schedule attempts.
- Foreign keys and delete rules: form trigger→workflow; submission→trigger; submission→execution (`n`); chain parent/child workflow, parent execution (`c`), child execution (`n`).
- NOT NULL columns for the new form/chain and V18 columns.
- Nullable V18 column existence checks: `webhook_deliveries.payload_json`, `locked_by`, `locked_until`, `dispatched_at`; `schedule_executions.dispatch_lease_until`, `dispatch_claim_token`. This prevents a schema that merely happens to satisfy the partial index from passing while the durability columns are absent.
- Partial indexes: webhook active poll, schedule lease, and the V15 `uk_workflow_executions_wf_user_idem_key` partial unique index with columns `(workflow_id, user_id, idempotency_key)`.
- Verification failures list the missing object and abort startup; there is no silent-pass path. Migration files/history are not modified.

## 9. Legacy scheduler decision

`WorkflowScheduler` is **retained**. Investigation showed it owns a distinct supported feature: one-shot `workflows.scheduledAt` exposed through create/update workflow requests and `WorkflowTriggersResponse.LegacyScheduleMetadata`. It is not the cron `workflow_schedules` engine, and its atomic claim (`scheduled=false WHERE scheduled=true AND status=CREATED`) prevents self-duplication across instances. Removing it would drop a supported API behavior. It now dispatches through `startTriggeredExecution(..., "SCHEDULE")`, so its executions carry provenance without changing its timing/claim semantics.

## 10. Changed-file inventory

Production (modified):

- `common/config/OrchestratorSchemaInvariantVerifier.java`
- `form/FormSubmissionDispatcher.java`
- `schedule/DurableScheduleDispatcher.java`
- `schedule/DurableSchedulePoller.java`
- `schedule/ScheduleExecution.java`
- `webhook/WebhookDelivery.java`
- `webhook/WebhookDeliveryStatus.java`
- `webhook/WebhookService.java`
- `webhook/dto/WebhookDeliveryResponse.java`
- `workflow/WorkflowController.java`
- `workflow/WorkflowScheduler.java`
- `workflow/WorkflowService.java`

Production (new):

- `db/migration/V18__add_trigger_dispatch_durability.sql`
- `schedule/ScheduleExecutionStore.java`
- `webhook/WebhookDeliveryDispatcher.java`
- `webhook/WebhookDeliveryPoller.java`
- `webhook/WebhookDeliveryStore.java`

Tests (new):

- `common/config/M0MigrationPostgreSqlTest.java`
- `common/config/M0SchemaVerifierPostgreSqlTest.java`
- `execution/TriggerProvenancePostgreSqlTest.java`
- `schedule/ScheduleOrphanRecoveryPostgreSqlTest.java`
- `webhook/WebhookDispatchDurabilityPostgreSqlTest.java`

Tests (modified for compatibility):

- `workflow/WorkflowSchedulerTest.java` — matcher updated for the six-argument `startTriggeredExecution(..., "SCHEDULE")`.
- `form/FormTriggerPostgreSqlTest.java` — one form-field entry added to fixture.

Pre-existing unrelated dirty/untracked files (not touched except the two listed test modifications): `.gitignore`, `gateway-service/.../GatewayRateLimitService.java`, and the pre-existing untracked reports/scripts. `FORM_TRIGGER_INVESTIGATION_REPORT.md` was never opened or modified.

## 11. Test results and commands

All commands run from `services/orchestrator-service` on Windows with Java 25, Docker 29.8.1, PostgreSQL Testcontainers `postgres:17`. Timezone forced to UTC in DB tests because `postgres:17` rejects the legacy `Asia/Calcutta` alias.

Focused M0 + existing trigger suites - **47/47 PASS** (after adding the six tester-identified gap tests):

```
.\mvnw.cmd -B test "-Dtest=WebhookDispatchDurabilityPostgreSqlTest,WebhookTriggersPostgreSqlTest,TriggerProvenancePostgreSqlTest,M0SchemaVerifierPostgreSqlTest,M0MigrationPostgreSqlTest,Step57DurableSchedulingPostgreSqlTest,ScheduleOrphanRecoveryPostgreSqlTest"
```

| Class | Tests | Result |
|---|---|---|
| `WebhookDispatchDurabilityPostgreSqlTest` | 13 | PASS |
| `WebhookTriggersPostgreSqlTest` (existing) | 3 | PASS |
| `TriggerProvenancePostgreSqlTest` | 7 | PASS |
| `M0SchemaVerifierPostgreSqlTest` | 6 | PASS |
| `M0MigrationPostgreSqlTest` (V17→latest) | 1 | PASS |
| `Step57DurableSchedulingPostgreSqlTest` (existing) | 5 | PASS |
| `ScheduleOrphanRecoveryPostgreSqlTest` | 12 | PASS |

Regression suites — **36/36 PASS** after restoring `_trigger.formKey` compatibility:

```
.\mvnw.cmd -B test "-Dtest=FormTriggerPostgreSqlTest,WorkflowChainingPostgreSqlTest,WorkflowSchedulerPostgreSqlTest,WorkflowSchedulerTest,WorkflowExecutionIdempotencyPostgreSqlTest,Step58ExecutionConcurrencyPostgreSqlTest,WorkflowTriggerFacadePostgreSqlTest,WorkflowTriggerFacadeServiceTest"
```

| Class | Tests | Result |
|---|---|---|
| `FormTriggerPostgreSqlTest` | 5 | PASS |
| `WorkflowChainingPostgreSqlTest` | 6 | PASS |
| `WorkflowSchedulerPostgreSqlTest` | 4 | PASS |
| `WorkflowSchedulerTest` | 7 | PASS |
| `WorkflowExecutionIdempotencyPostgreSqlTest` | 4 | PASS |
| `Step58ExecutionConcurrencyPostgreSqlTest` | 3 | PASS |
| `WorkflowTriggerFacadePostgreSqlTest` | 4 | PASS |
| `WorkflowTriggerFacadeServiceTest` | 3 | PASS |

Coverage mapping (crash-injection tests, not helper-only):

- Webhook: normal dispatch; crash after acceptance; crash after execution creation (reuses execution); lease expiry/retry; concurrent claims; duplicate provider delivery; stable key format; stale-worker fencing; retry exhaustion; MockMvc API compatibility.
- Schedule: normal fire; crash after `CLAIMED`; crash after finalize before advance; lease expiry/backoff; concurrent recovery; crash after execution creation (reuses execution); stable identity; stale fencing; next-fire correctness; timezone/pinned-version regression.
- Provenance: MANUAL, SCHEDULE, WEBHOOK, FORM_SUBMISSION, WORKFLOW_CHAIN, plus recovered schedule and webhook dispatches.
- Verifier: healthy schema; missing V15 idem index; missing `form_triggers`/`form_submissions`; missing `workflow_chain_dispatches` — each fails verification.
- Migration: Flyway target 17, representative pre-V18 rows, migrate to latest, columns/constraints/indexes exist and row data/defaults preserved.

Compilation: `.\mvnw.cmd -B compile -DskipTests` — BUILD SUCCESS.

Post-review re-verification (after integrating reviewer findings):

- Focused suite: **47/47 PASS** (`WebhookDispatchDurabilityPostgreSqlTest` 13, `WebhookTriggersPostgreSqlTest` 3, `TriggerProvenancePostgreSqlTest` 7, `M0SchemaVerifierPostgreSqlTest` 6, `M0MigrationPostgreSqlTest` 1, `Step57DurableSchedulingPostgreSqlTest` 5, `ScheduleOrphanRecoveryPostgreSqlTest` 12).
- Six gap tests added after the independent tester's coverage review: webhook expired-claim exhaustion -> `FAILED` without an execution; future `next_attempt_at` not claimed until due; disabled trigger -> `FAILED` without execution; schedule recovery attempt exhaustion -> `FAILED` + next-fire advance + claim cleared; fresh schedule lease not recovered; missing V18 durability column (`locked_by`) fails verification and names the column.
- Regression suite: **36/36 PASS** (`FormTriggerPostgreSqlTest` 5, `WorkflowChainingPostgreSqlTest` 6, `WorkflowSchedulerPostgreSqlTest` 4, `WorkflowSchedulerTest` 7, `WorkflowExecutionIdempotencyPostgreSqlTest` 4, `Step58ExecutionConcurrencyPostgreSqlTest` 3, `WorkflowTriggerFacadePostgreSqlTest` 4, `WorkflowTriggerFacadeServiceTest` 3).
- `WorkflowSchedulerTest` needed a mock matcher update because the legacy scheduler now routes through the six-argument `startTriggeredExecution(..., "SCHEDULE")`; behavior is unchanged.

Environment note: two earlier runs showed intermittent PostgreSQL I/O drops (`SQLSTATE 08006`) from the local Docker/Testcontainers engine and one Docker Hub TLS timeout; reruns passed. These were environment failures, not assertion failures in the final state.

## 12. Known limitations and operational considerations

1. Webhook delivery rows store the validated provider payload (`payload_json`) for crash recovery. This may contain customer data already accepted by the trigger; treat DB access accordingly. Signing secrets are never stored in the delivery row.
2. The synchronous ingress path returns `202 ACCEPTED` when a transient failure schedules a poller retry, instead of surfacing a non-durable 4xx/5xx. Terminal failures still return the existing conflict/error contract. This is the intended durable-acceptance behavior.
3. Recovery polling intervals and lease/attempt settings are configurable (`orynx.webhooks.poll-interval-ms`, `orynx.webhooks.lease-seconds`, `orynx.webhooks.max-attempts`, `orynx.webhooks.base-backoff-ms`, `orynx.webhooks.max-backoff-ms`; schedule uses existing scheduler properties plus `DEFAULT_LEASE_MS`).
4. A provider retry that arrives while the first delivery is still `CLAIMED` returns `DUPLICATE` with `executionId=null` until dispatch completes; this is the audit-approved pending semantics.
5. Legacy one-shot schedules have no per-fire delivery identity; they are attributed `SCHEDULE` but remain a single activation.
6. Recovery uses epoch-millis leases (`schedule_executions`) and `TIMESTAMPTZ` locks (`webhook_deliveries`); clock skew between orchestrator instances must stay well inside the lease window.
7. No migration was added to change `execution-service`; no task-engine/observability-service revival.

## 13. Agent / model invocation report

| Stage | Agent | Configured model | Runtime model / provider | Session | Status | Work |
|---|---|---|---|---|---|---|
| Preflight, design, integration | Build (architect role) | `opencode/deepseek-v4.1-flash-free` | UNVERIFIED (current session telemetry not exposed) | current | completed | preflight, audit synthesis, design, integration, test triage, report |
| Backend implementation + tests | `@senior-coder` | `nvidia-second/nvidia/nemotron-3-ultra-550b-a55b` | UNVERIFIED | `ses_d962e713dffeM0J7sVY04iGvgI` | completed | V18, webhook/schedule/provenance/verifier, 5 test classes |
| Independent verification | `@tester` | `opencode/mimo-v2.6-flash-free` | UNVERIFIED | `ses_d95f87085ffe9hkPbbXAzqa42s` | completed | reran focused/regression suites; diagnosed clock-skew and stale-matcher failures; produced coverage matrix and gap list |
| Final review | `@code-reviewer` | `nvidia/mistralai/mistral-large-4-1t-a52b` | UNVERIFIED | not exposed to Build | completed | read-only migration/TX/race/fencing/security review; no blocker/critical |
| Gap-test implementation | `@fast-coder` | `opencode/nemotron-3.5-lightning-free` | UNVERIFIED | `ses_d95c9f360ffeUvPLRbvZ9EyHLg` | completed | added 6 tester-identified behavioral tests; no production files changed |
| Hardening analysis | `@architect` | `opencode/deepseek-v4.1-flash-free` | UNVERIFIED | `ses_d906dcc9affe24jvkPGkO80eYs` | completed | nullable-user reachability, fencing reachability, V18 gaps (read-only) |
| Hardening review | `@code-reviewer` | `nvidia/mistralai/mistral-large-4-1t-a52b` | UNVERIFIED | `ses_d906dcc98ffeFiUuOIl3yGcmN9` | completed | HIGH nullable-user, MEDIUM webhook fencing, LOW catch-path/payload findings (read-only) |
| Hardening verification | `@tester` | `opencode/mimo-v2.6-flash-free` | UNVERIFIED | `ses_d90406f79ffenQQ1Fw7UVcw8Jw` | completed (see §14.4) | reran focused + regression suites after fixes; git hygiene check |

No provider fallback or model change was performed. Runtime provider telemetry is not exposed by this harness, so configured IDs are not claimed as proof of actual invocation; all runtime model fields are marked UNVERIFIED. If NVIDIA rate limiting occurs, retries are not aggressive and completed work is preserved.

### Final verdict

**M0 COMPLETE.** The independent reviewer reported no blocker or critical findings. The HIGH/MEDIUM findings were resolved and re-verified:

- **H1** — a first transient schedule dispatch failure no longer terminalizes the reservation or advances the fire. `fenceRetry` keeps the row `CLAIMED` with a fresh lease; `SlotResult.NO_ADVANCE_RETRY` makes TX5 skip `next_fire_at` advancement. `fenceFail` is used only for permanent errors or attempt exhaustion.
- **H2** — webhook synchronous dispatch that loses the claim race now reads and reports the durable delivery state instead of returning a spurious conflict; this avoids provider retries with new delivery IDs.
- **M1** — fenced finalize writes `failure_reason = NULL` when status is `DISPATCHED` instead of the sanitizer default.
- **M2** — terminal webhook failures rethrow the original terminal exception, preserving pre-M0 HTTP status and message contract.
- **M3** — attempt counting was unified: the claim increments on every claim and the dispatcher records the claimed attempt number, removing double counting.
- **L1** — the verifier now checks the nullable V18 durability columns as well.
- **L2** — dead webhook sanitizer code removed.

Non-blocking residuals are recorded in §12; §14 supersedes two of them (`user_id` NULL uniqueness edge and shared worker-id fencing, both hardened in the final pass). The independent tester's six coverage gaps were closed with behavioral tests and the focused suite was re-run green. No criterion in the completion gate is unmet. **Final verdict after hardening: M0 VERIFIED COMPLETE (see §14.5).**

## 14. Final hardening verification (independent)

Scope: nullable-`user_id` idempotency, worker fencing, V18 migration safety on populated/fresh schemas, and completion-state hygiene. Agents: `@architect` (`ses_d906dcc9affe24jvkPGkO80eYs`), `@code-reviewer` (`ses_d906dcc98ffeFiUuOIl3yGcmN9`), `@tester` (`ses_d90406f79ffenQQ1Fw7UVcw8Jw`); configured models per §13, runtime telemetry UNVERIFIED, no provider fallback. Maximum two concurrent agents; architect and reviewer ran in parallel (both read-only), tester ran after fixes.

### 14.1 Nullable `user_id` idempotency — latent, now explicit and tested

Evidence chain: the V15 partial unique index covers only rows with `user_id IS NOT NULL`; execution `user_id` is stamped from `workflow.user_id` (`WorkflowService.java:1758`), which is a nullable column (`V1`, `Workflow.java:52`). A PostgreSQL reproduction test (`WorkflowExecutionIdempotencyPostgreSqlTest#nullableUserWorkflow_SameIdempotencyKeyCreatesOnlyOneExecution`: workflow `user_id` set to NULL via JDBC, two `startTriggeredExecution` calls with the same `schedule:` key) **passed before the fix** — Hibernate 6 rewrites equality with a null parameter to `IS NULL`, and `getWorkflowForUpdate`'s pessimistic workflow lock serializes concurrent starts, so the second call observes and returns the first execution. No duplicate is reproducible through the service path today; reachability in production is limited to legacy NULL-owner workflows/schedules (new creation paths require an authenticated user).

Hardening applied anyway (deterministic regardless of provider/equality semantics, no schema change):

- `WorkflowExecutionRepository.findByWorkflowIdAndIdempotencyKey(workflowId, key)` added.
- `startExecutionTransactional` branches on `workflow.getUserId() == null` to use the workflow-scoped finder.
- The `DataIntegrityViolationException` recovery path no longer guards on the caller `userId` parameter; it tries the by-user lookup and falls back to the workflow-scoped lookup (fixes the reviewer's LOW param-vs-workflow mismatch).
- Deliberately **not** done: widening the V15 index predicate (PostgreSQL treats NULLs as distinct, so predicate-only widening enforces nothing) and no V19 expression index (riskier on populated DBs with possible pre-existing NULL-user duplicates; the app-level guarantee plus the workflow lock is sufficient).

The regression test above now pins the behavior with the explicit branch, including `user_id IS NULL` on the stored execution, one outbox event, and identical returned execution id. Non-null behavior is unchanged (existing idempotency suite).

### 14.2 Worker fencing — schedule token-fenced; webhook now per-invocation identity

- Schedule: tokens are minted per recovery call (`ScheduleExecutionStore.recoverExpiredClaims`) and per reservation; `fenceFinalize`/`fenceRetry`/`fenceFail` require `dispatch_claim_token` match. A single token for a whole recovery batch is safe because only the minting thread finalizes those row ids and any other recoverer mints a different token. The schedule poller also uses a fresh worker id per poll. No defect found.
- Webhook: fencing was `locked_by` only, with bean-scoped constant ids in both `WebhookDeliveryDispatcher` and `WebhookService`. The reviewer argued the 8-thread scheduler pool allows overlapping pollers; the architect countered that `@Scheduled(fixedDelay)` registrations cannot overlap themselves (next run is scheduled after the current returns), which is correct for the webhook poller — so same-id overlap is not reachable through the registered poller today. Ingress already used a different bean id than the poller.
- Fix applied as defense-in-depth (no schema change): `WebhookDeliveryDispatcher.pollAndDispatchOnce()` and `dispatchById(id)` now mint a fresh worker identity per invocation, and `WebhookService` mints one per ingest. New PG test `overlappingPollerInvocations_CreateExactlyOneExecutionAndStaleWorkerCannotFinalize`: a stale claim whose lease expires, four concurrent invocation-scoped polls → exactly one dispatched execution; stale `markDispatched`/`markRetryWait` both return false and leave the `DISPATCHED` state and execution id untouched.

### 14.3 Migration safety

- Fresh schema: every PG suite migrates Flyway to latest (V18) on an empty `postgres:17` container.
- Populated V17→V18: `M0MigrationPostgreSqlTest` inserts an `ACCEPTED` webhook delivery, a `CLAIMED` schedule execution, form and chain rows at V17, migrates, and asserts data/defaults preserved, status CHECK includes `CLAIMED`, attempt CHECKs and both partial indexes exist. Two assertions were added in this pass: legacy `payload_json IS NULL` and legacy `dispatch_lease_until IS NULL` are preserved.
- Semantics of those legacy rows are intended and now documented: `payload_json NULL` deliveries dispatch with an empty provider payload (only `_trigger` metadata) because the pre-M0 code never stored the payload — the execution still occurs exactly once; `dispatch_lease_until NULL` CLAIMED rows are immediately recoverable by design.
- V18 ↔ verifier parity was independently confirmed line-by-line (status tokens, attempt CHECKs, NOT NULL columns, partial indexes, V15 index). V18's `DROP/ADD CONSTRAINT` blocks briefly on `ACCESS EXCLUSIVE` and its non-concurrent index builds block writes on very large tables; this is a deploy-window operational note, not a correctness issue, and no data is rewritten or lost (PG11+ fast defaults for the constant-default columns; `NOW()` defaults rewrite `webhook_deliveries` once).

### 14.4 Completion state (rerun + hygiene)

Independent rerun by `@tester` after the hardening fixes (no files edited by the tester):

- Command 1 (focused M0 + idempotency): **53/53 PASS** — `WebhookDispatchDurabilityPostgreSqlTest` 14 (incl. the new overlapping-poller test), `WebhookTriggersPostgreSqlTest` 3, `TriggerProvenancePostgreSqlTest` 7, `M0SchemaVerifierPostgreSqlTest` 6, `M0MigrationPostgreSqlTest` 1, `Step57DurableSchedulingPostgreSqlTest` 5, `ScheduleOrphanRecoveryPostgreSqlTest` 12, `WorkflowExecutionIdempotencyPostgreSqlTest` 5 (incl. the new nullable-user test).
- Command 2 (regression): **32/32 PASS** — `FormTriggerPostgreSqlTest` 5, `WorkflowChainingPostgreSqlTest` 6, `WorkflowSchedulerPostgreSqlTest` 4, `WorkflowSchedulerTest` 7, `Step58ExecutionConcurrencyPostgreSqlTest` 3, `WorkflowTriggerFacadePostgreSqlTest` 4, `WorkflowTriggerFacadeServiceTest` 3.
- No environment flakes in the final runs; only post-test context-shutdown noise (closed Hikari pools / unavailable local Kafka) that did not affect results.
- Hygiene: `git diff --cached` is empty (nothing staged); `FORM_TRIGGER_INVESTIGATION_REPORT.md` remains untracked and was never opened. Pre-existing dirty files (`.gitignore`, gateway rate-limit service) were not touched by M0; all M0 changes are confined to `services/orchestrator-service` plus `docs/M0_TRIGGER_DISPATCH_DURABILITY_REPORT.md`. No commit, push, deploy, reset, stash, or branch switch was performed.

### 14.5 Final acceptance assessment

**M0 VERIFIED COMPLETE.**

- Nullable `user_id`: no duplicate reproducible through any service path (reproduction passed pre-fix via Hibernate null-rewrite + workflow lock); the explicit workflow-scoped branch and catch-path fallback make the guarantee deterministic and are pinned by a PG test for both NULL and non-NULL users. No schema change was needed.
- Worker fencing: schedule fencing is token-based and sound (batch-token concern disproven); webhook same-worker overlap is not reachable through the `fixedDelay` poller (architect's analysis prevails over the reviewer's pool-size claim), and per-invocation worker identities now remove the bean-constant weakness as defense-in-depth, pinned by a concurrency PG test.
- Migration: V18 verified on fresh schema and on populated V17 data (ACCEPTED/CLAIMED legacy rows preserved with intended recovery semantics); verifier expectations match the migration exactly.
- Reviewer had no blocker/critical findings; its HIGH/MEDIUM/LOW items are resolved or disproven with evidence above. Focused (53) and regression (32) suites pass on the final tree.
