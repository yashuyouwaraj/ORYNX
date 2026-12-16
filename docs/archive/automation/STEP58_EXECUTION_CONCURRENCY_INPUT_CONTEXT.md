# OrynX Step 58 — Execution Concurrency Decoupling & Execution Input Context

## 1. Overview & Motivation

Prior to Step 58, OrynX workflow runtime state was keyed by `workflow_id` rather than `execution_id` across both `orchestrator-service` and `execution-service`:
- `WorkflowService.startExecution(...)` rejected new executions whenever `workflow.status` was `RUNNING` or `PAUSED`.
- `ExecutionCoordinationService` used `workflow_id` as the primary key of `workflow_execution_coordination`, and `TaskCheckpointService` enforced uniqueness on `(workflow_id, task_key)`.
- `ExecutionEventConsumer` updated shared `WorkflowTask` rows directly, causing concurrent runs of the same workflow to collide.
- Workflows had no bounded per-execution runtime input payload (`{{input.<path>}}`).

Step 58 decouples execution runtime state from `workflow_id` to `execution_id` and introduces a secure, bounded runtime input context.

---

## 2. Database Schema & Invariant Verification

### `orchestrator-service` (`V8__decouple_execution_state_and_input_context.sql`)
- `workflows`:
  - Added `max_concurrent_executions INTEGER NOT NULL DEFAULT 10` (`>= 1`).
- `workflow_executions`:
  - Added `input_json TEXT` and `output_json TEXT`.
  - Added partial/status index `idx_wf_exec_wf_status ON workflow_executions (workflow_id, status)`.
- `workflow_execution_tasks`:
  - New execution-scoped task state table (`id`, `execution_id` FK -> `workflow_executions(id)` ON DELETE CASCADE, `workflow_id`, `task_key`, `name`, `task_type`, `status`, `execution_order`, `depends_on_json`, `config_json`, `when_json`, `join_policy`, `retry_policy_json`, `timeout_ms`, `output_json`, `error_message`, `started_at`, `completed_at`, `retry_count`, `max_retries`).
  - Unique constraint `uk_exec_task_key (execution_id, task_key)` and index `idx_wf_exec_tasks_exec_order (execution_id, execution_order)`.
- `OrchestratorSchemaInvariantVerifier`:
  - Verifies `workflow_execution_tasks` presence, `uk_exec_task_key`, required NOT NULL columns, `workflows.max_concurrent_executions`, and `workflow_executions.input_json`/`output_json`.

### `execution-service` (`V4__decouple_execution_coordination_and_checkpoints.sql`)
- `workflow_execution_coordination`:
  - Backfills `execution_id` from `workflow_id` if null, promotes `execution_id` to `PRIMARY KEY`, keeps `workflow_id` indexed (`idx_exec_coord_wf_id`), and adds `input_json TEXT`.
- `workflow_task_checkpoints`:
  - Adds `execution_id BIGINT NOT NULL`, drops `uk_wf_task_checkpoint`, and adds `uk_exec_task_checkpoint UNIQUE (execution_id, task_key)` plus `idx_wf_task_cp_exec_id`.
- `ExecutionSchemaInvariantVerifier`:
  - Verifies `PRIMARY KEY (execution_id)` on `workflow_execution_coordination`, `uk_exec_task_checkpoint` on `workflow_task_checkpoints`, and NOT NULL `execution_id` / `workflow_id`.

---

## 3. Execution Concurrency Decoupling

- **Concurrent Admission (`WorkflowService.startExecution`)**:
  - Removed the `workflow.status == RUNNING/PAUSED` rejection.
  - Enforces `maxConcurrentExecutions` via `workflowExecutionRepository.countByWorkflowIdAndStatusIn(workflowId, List.of(RUNNING, PAUSED))`, returning `409 Conflict` when at capacity.
  - Persists execution-scoped `WorkflowExecutionTask` rows for each new execution.
  - Compatible with Step 57 `ScheduleConcurrencyPolicy.ALLOW` (multiple scheduled runs can execute concurrently up to `maxConcurrentExecutions`).
- **Execution-Scoped Coordination & Checkpoints (`execution-service`)**:
  - `ExecutionCoordinationService` keys leases by `coordKey = executionId != null ? executionId : workflowId` (`WorkflowExecutionCoordination` `@Id executionId`).
  - `TaskCheckpointService` keys checkpoints by `executionId` while preserving `workflowId` via `WORKFLOW_ID_CONTEXT` ThreadLocal for FK/metadata integrity.
  - `DagExecutionCoordinator` carries `coordKey` and `executionId` on emitted `TaskStartedEvent`, `TaskCompletedEvent`, and `WorkflowCompletedEvent`.
- **Execution-Scoped Consumer & Summary Status (`ExecutionEventConsumer`)**:
  - Resolves `WorkflowExecution` by `executionId` (falling back to latest execution when `executionId == null` for legacy events).
  - Updates `WorkflowExecutionTask` rows for the specific `executionId` and recomputes `Workflow.status` deterministically from remaining `RUNNING`/`PAUSED` executions.

---

## 4. Bounded Runtime Input Context & Security

- **Input Validation (`ExecutionInputValidator`)**:
  - Enforces max serialized size (`32 KB`), max nesting depth (`8`), and max element count (`256`).
  - Rejects `{{secret:...}}` syntax anywhere in runtime input payloads (`400 Bad Request`) to prevent secret injection.
- **Definition Validation (`DagValidator`)**:
  - Validates `{{input.<path>}}` expressions in task configs and `when` conditions using `INPUT_EXPR_PATTERN`, enforcing path depth and array index bounds.
- **Single-Pass Resolution (`DagDataflowResolver` & `DagConditionEvaluator`)**:
  - Resolves `{{input.<path>}}` in task configs and `when` conditions alongside `{{tasks.<key>.output.<path>}}`.
  - Secret resolution (`{{secret:...}}`) is performed in a single non-recursive pass so values interpolated from `{{input.*}}` are never re-scanned as secret placeholders.

---

## 5. APIs & Frontend

- **New Execution-Scoped Endpoints (`WorkflowController`)**:
  - `GET /api/v1/workflows/{id}/executions/{executionId}` — returns execution metadata including `inputJson` and `outputJson`.
  - `GET /api/v1/workflows/{id}/executions/{executionId}/tasks` — returns execution-scoped task statuses and outputs.
  - `PATCH /api/v1/workflows/{id}/executions/{executionId}/cancel`, `/pause`, `/resume` — execution-scoped lifecycle control without colliding with concurrent executions of the same workflow.
- **Frontend (`WorkflowDetailView.tsx`, `executionInputHelpers.ts`, `api.ts`, `websocket.ts`)**:
  - `Run Execution` modal with client-side JSON validation (`validateAndParseExecutionInput` enforcing object root, byte/depth/element/key/string bounds, and `{{secret:...}}` ban).
  - Selecting an execution in the history panel drives graph tasks, operational summary, diagnostics, logs, timeline, and inspector from `executionTasks` with request-generation race guards and `sanitizeJsonPayload` redaction for `inputJson`/`outputJson`.

---

## 6. Verification Summary

- **Orchestrator Service (`orchestrator-service`)**:
  - `.\mvnw.cmd -B test` (with CI exclusions): **393/393 passed**, including `Step58ExecutionConcurrencyPostgreSqlTest` (PostgreSQL 17 Testcontainers).
- **Execution Service (`execution-service`)**:
  - `.\mvnw.cmd -B clean test` (with CI exclusions): **187/187 passed**, including `Step58InputDataflowAndCoordinationPostgreSqlTest` (PostgreSQL 17 Testcontainers).
- **Gateway Service (`gateway-service`)**:
  - `.\mvnw.cmd test -B`: **113/113 passed**.
- **Frontend (`frontend`)**:
  - `npm test`: **117/117 passed** (including `step58-execution-input.test.ts`), `npm run typecheck`, `npm run lint`, and `npm run build` all passed.
- **Isolated Live Multi-Container Verification (`orynx-s58verify`)**:
  - All 9 services booted healthy (`postgres`, `redis`, `kafka`, `auth-service`, `planning-service`, `orchestrator-service`, `execution-service`, `gateway-service`, `frontend`).
  - Verified `400` rejection of `{{secret:...}}` input injection and concurrent execution of the same workflow (`exec1=1`, `exec2=2`) with isolated `{{input.region}}` / `{{input.customer.tier}}` outputs.

---

## 7. Known Remaining Technical Debt (Out of Step 58 Scope)

- `TaskExecutor.java` in `execution-service` (legacy non-DAG executor using `Math.random()`) and `WorkflowExecutionEngine.java` in `orchestrator-service` (legacy local executor) remain untouched and out of Step 58 removal scope.
- `RedisWorkflowAdmissionController` still tracks global/user concurrency per `workflowId` rather than per `executionId` (slot release is gated on `remainingRunning == 0`).
- Workflow-level `retryWorkflow` / `cancelWorkflow` / `pauseWorkflow` / `resumeWorkflow` endpoints remain available for legacy single-execution callers; execution-scoped `/executions/{executionId}/cancel|pause|resume` should be preferred for concurrent workflows (per-execution `retry` and URL `?executionId=` persistence are deferred to follow-up).
