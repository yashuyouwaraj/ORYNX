# OrynX Step 63 & Step 64 — HITL Pause Atomicity, Regression Tests & Cross-Service E2E

## 1. Step 63 Root Cause & Fix (`HUMAN_WAIT` Pause Atomicity)

### Root Cause
Prior to Step 63 (`d82c2af`), `HumanWaitService.createWaitFromDagNode` executed inside `PROPAGATION_REQUIRES_NEW` while invoked from `@Transactional ExecutionEventConsumer.consumeWorkflowExecutionPaused`. As a result, the `PENDING` row in `human_waits` committed **before** the enclosing consumer transaction committed `WorkflowExecution.status = PAUSED`. A client polling `/api/v1/human-waits?status=PENDING` could observe and approve the wait while `workflow_executions.status` was still `RUNNING`, causing `WorkflowService.resumeExecution` to fail with `Cannot resume execution <id>: current state is RUNNING`.

### Fix Implemented (`d82c2af`)
- **`HumanWaitRepository.insertPendingIfAbsent`**: Uses a native PostgreSQL `INSERT ... ON CONFLICT (execution_id, COALESCE(task_key, '')) WHERE status = 'PENDING' DO NOTHING` targeting the partial unique index `uk_human_waits_active_exec_task`.
- **`HumanWaitService.createWaitFromDagNode`**: Annotated with `@Transactional` (`PROPAGATION_REQUIRED`) so it participates in `ExecutionEventConsumer.consumeWorkflowExecutionPaused`'s transaction. Both `WorkflowExecution.status = PAUSED` and the `PENDING` `human_waits` row commit atomically, while duplicate Kafka deliveries remain idempotent no-ops without poisoning the transaction.

---

## 2. Automated PostgreSQL Regression Test (Step 64)

**File:** `services/orchestrator-service/src/test/java/com/orynx/orchestrator/hitl/Step63HumanWaitPauseAtomicityPostgreSqlTest.java`

### What It Verifies
1. **Atomic Visibility Barrier (`pendingHumanWaitIsNotVisibleBeforeExecutionPausedCommits`)**
   - Uses a `CountDownLatch` pre-commit barrier inside an explicit `TransactionTemplate` wrapping `consumeWorkflowExecutionPaused` (no sleeps or timing assumptions).
   - Verifies from a separate read-only PostgreSQL `READ COMMITTED` transaction that while the pause transaction is uncommitted, `WorkflowExecution.status` is still `RUNNING` and **no** `PENDING` `human_waits` row is visible (deterministically fails under the pre-Step-63 `REQUIRES_NEW` behavior).
   - Releases the barrier, verifies both `PAUSED` and the single `PENDING` wait become visible atomically, and confirms immediate `POST /api/v1/human-waits/{id}/respond` approval succeeds with `APPROVED` and `resumeDispatchStatus = DISPATCHED`.
2. **Duplicate Kafka Delivery Idempotency (`duplicatePausedEventDeliveryIsIdempotentWithoutRollingBackTransaction`)**
   - Re-delivers `WorkflowExecutionPausedEvent` both in separate transactions and within the same transaction, asserting no exception, `status.isRollbackOnly() == false`, `WorkflowExecution.status == PAUSED`, and a single preserved `PENDING` wait row.

### Run Command
Requires Docker (for PostgreSQL 17 Testcontainers) and Java 21. Automatically included in the `backend-orchestrator` job in `.github/workflows/ci.yml`.

```bash
cd services/orchestrator-service
JWT_SECRET='ci-orchestrator-service-test-secret-at-least-32-bytes!!' \
  ./mvnw -B test -Dtest=Step63HumanWaitPauseAtomicityPostgreSqlTest
```

PowerShell:
```powershell
$env:JWT_SECRET='ci-orchestrator-service-test-secret-at-least-32-bytes!!'
Set-Location services/orchestrator-service
.\mvnw.cmd -B test -Dtest=Step63HumanWaitPauseAtomicityPostgreSqlTest
```

---

## 3. Automated Cross-Service E2E Regression Suite (Step 64)

**File:** `scripts/e2e/step64-cross-service.e2e.test.mjs`

Uses Node's built-in `node:test` runner (zero external dependencies; matches `frontend/package.json`). Uses a disposable test user and ephemeral random password per run, never logs passwords/JWTs/webhook signing secrets, and revokes the disposable JWT via `POST /api/v1/users/logout` on teardown.

### Prerequisites
1. **Node.js 22+** (built-in `node:test`, `fetch`, `node:crypto`).
2. **Running full OrynX stack** (PostgreSQL, Redis, Kafka, `auth-service`, `orchestrator-service`, `execution-service`, `gateway-service`, `frontend` — e.g. via `docker compose up -d`).
3. **`ORYNX_SECRETS_MASTER_KEY` configured on `orchestrator-service`**: Must be a valid 256-bit key (e.g. 32-byte Base64 AES-256 key) so `AesGcmSecretCipher` can encrypt webhook signing secrets on `POST /api/v1/webhooks/triggers`. If unset, webhook trigger creation fails closed with HTTP `500`.

### Environment Variables
| Variable | Required | Description |
| :--- | :---: | :--- |
| `ORYNX_E2E_GATEWAY_URL` | Yes | Base URL of `gateway-service` (e.g. `http://localhost:8080`). No implicit default. |
| `ORYNX_E2E_FRONTEND_URL` | Yes | Base URL of `frontend` (e.g. `http://localhost:3000`). No implicit default. |
| `ORYNX_E2E_ALLOW_LOCALHOST` | Conditional | Must be `"true"` when targeting `localhost`, `127.0.0.1`, or `::1` (mirrors `scripts/smoke/smoke-test.sh`). |
| `ORYNX_E2E_POLL_TIMEOUT_MS` | No | Async polling timeout in milliseconds (default: `30000`). |

### What It Verifies
1. **Auth + Capability Registry + Rate Limiting**: Disposable user registration (verifying no `$2a$` bcrypt leak), login JWT issuance, `GET /api/v1/capabilities` returning `200` with valid numeric `X-RateLimit-Limit` / `X-RateLimit-Remaining` headers, and non-admin `USER` `POST /api/v1/capabilities` rejected with `403`.
2. **Webhook Triggers + HMAC-SHA256 Ingress + Rate Limiting + Duplicate Delivery**: Workflow creation, `POST /api/v1/webhooks/triggers` (`201`) returning a one-time `signingSecret` hidden (`null`) on subsequent `GET`, invalid HMAC rejected (`401`), valid HMAC accepted (`202`) with `X-RateLimit-*` headers, duplicate `X-Webhook-Delivery` idempotently returning `200`, and delivery audit history recording `DISPATCHED` with `executionId`.
3. **DAG-Native `HUMAN_WAIT` (APPROVAL & SIGNAL) + Payload Dataflow**:
   - **APPROVAL**: Pauses at `HUMAN_WAIT`, confirms execution is atomically `PAUSED` when `PENDING` wait appears, rejects premature manual resume (`400`), approves with payload (`APPROVED` / `DISPATCHED`), and verifies downstream `ECHO` task completes with propagated payload and `respondedByEmail`.
   - **SIGNAL**: Pauses at `SIGNAL` node, rejects mismatched `signalName` (`400`), accepts expected signal with payload (`SIGNALLED` / `DISPATCHED`), and verifies downstream task completes with propagated payload.
4. **Frontend Routes & Gateway CORS Preflight**: `GET /approvals` and `GET /webhooks` return `200` with Next.js HTML; `OPTIONS` preflight on `/api/v1/human-waits` and `/api/v1/webhooks/triggers` returns `200` with matching `Access-Control-Allow-Origin`.

### Cross-Topic Execution-State & Watermark Lost-Update Fixes & Regression Coverage
During Step 64 live multi-container verification, test `3a` (`prep [NOOP] -> approve_deploy [HUMAN_WAIT] -> deploy [ECHO]`) exposed cross-topic lost-update races across `ExecutionEventConsumer` (`services/orchestrator-service/src/main/java/com/orynx/orchestrator/execution/ExecutionEventConsumer.java`):
- `task-completed`, `task-started`, `workflow-execution-paused`, and `workflow-completed` are consumed concurrently on separate Kafka listener threads.
- Previously, `consumeTaskCompleted` loaded a managed `WorkflowExecution` entity while `status = RUNNING` and saved/flushed the full entity—overwriting a concurrently committed `PAUSED` or `COMPLETED` state (and terminal timestamps) back to `RUNNING`. Conversely, `consumeWorkflowCompleted` loaded a managed `WorkflowExecution` with an older `lastCompletedExecutionOrder` and saved/flushed the full entity—regressing a higher watermark committed concurrently by `consumeTaskCompleted`.
- **Fix:** `consumeTaskStarted`, `consumeTaskCompleted`, and `consumeWorkflowCompleted` now detach the loaded `WorkflowExecution` entity (`entityManager.detach(execution)`) so Hibernate dirty-checking never flushes stale full-row `UPDATE`s, and persist only their owned columns via atomic native SQL updates on `WorkflowExecutionRepository`:
  - `advanceLastCompletedExecutionOrder` (monotonic watermark update, guarded by `status <> 'CANCELLED'`)
  - `advanceExecutionGenerationIfHigher` (monotonic generation update, guarded by `status <> 'CANCELLED'`)
  - `completeExecution` (terminal `status`, `completed_at`, `duration_ms` update without touching `last_completed_execution_order`, guarded by `status NOT IN ('CANCELLED', 'COMPLETED', 'FAILED', 'PAUSED')`)
- **Deterministic Regression Tests:**
  - `services/orchestrator-service/src/test/java/com/orynx/orchestrator/execution/TaskCompletedLostUpdatePostgreSqlTest.java` — uses `CountDownLatch` barriers to verify concurrent `consumeTaskCompleted` cannot overwrite `PAUSED` or `COMPLETED` (and `completedAt`/`durationMs`) while still advancing `lastCompletedExecutionOrder`.
  - `services/orchestrator-service/src/test/java/com/orynx/orchestrator/execution/WorkflowCompletedWatermarkRacePostgreSqlTest.java` — uses `CountDownLatch` barriers to verify `consumeWorkflowCompleted` reading an older watermark cannot regress a higher `lastCompletedExecutionOrder` concurrently committed by `consumeTaskCompleted`, while still persisting `COMPLETED` and terminal timestamps.

```bash
cd services/orchestrator-service
JWT_SECRET='ci-orchestrator-service-test-secret-at-least-32-bytes!!' \
  ./mvnw -B test -Dtest=WorkflowCompletedWatermarkRacePostgreSqlTest,TaskCompletedLostUpdatePostgreSqlTest
```

### Run Commands

Bash:
```bash
ORYNX_E2E_GATEWAY_URL=http://localhost:8080 \
ORYNX_E2E_FRONTEND_URL=http://localhost:3000 \
ORYNX_E2E_ALLOW_LOCALHOST=true \
node --test scripts/e2e/step64-cross-service.e2e.test.mjs
```

PowerShell:
```powershell
$env:ORYNX_E2E_GATEWAY_URL='http://localhost:8080'
$env:ORYNX_E2E_FRONTEND_URL='http://localhost:3000'
$env:ORYNX_E2E_ALLOW_LOCALHOST='true'
node --test scripts/e2e/step64-cross-service.e2e.test.mjs
```
