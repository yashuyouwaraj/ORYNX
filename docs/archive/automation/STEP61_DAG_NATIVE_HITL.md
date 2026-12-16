# OrynX Step 61 — DAG-Native Human-in-the-Loop Tasks & Payload Dataflow

## 1. Overview & Architecture

Step 61 integrates Step 60's durable `human_waits` subsystem directly into OrynX's DAG validation, execution, checkpointing, and inter-task dataflow pipeline—with **zero new Kafka topics** and **zero new database migrations**.

```
Workflow DAG (HUMAN_WAIT node)
   │
   ▼  (1) DagExecutionCoordinator runs HumanWaitTaskHandler
   │      -> sets paused=true, records HumanWaitSpec (resolved prompt/config)
   │      -> writes WorkflowExecutionPausedEvent(humanWaits=[...]) via execution outbox
   ▼  (2) ExecutionEventConsumer.consumeWorkflowExecutionPaused (orchestrator-service)
   │      -> verifies generation fencing & non-terminal execution state
   │      -> marks execution PAUSED & idempotently creates PENDING human_waits row
   ▼  (3) Human responds via POST /api/v1/human-waits/{waitId}/respond
   │      -> Phase 1: commits APPROVED/SIGNALLED + writes response payload to
   │                  workflow_execution_tasks.output_json (TaskStatus.COMPLETED)
   │      -> Phase 2: WorkflowService.resumeExecution increments generation and enqueues
   │                  WorkflowExecutionRequestEvent(RESUME, completedTaskKeys, completedTaskOutputs)
   ▼  (4) DagExecutionCoordinator resumes on new generation
          -> restores completedTaskOutputs into outputsByTaskKey & checkpoints task COMPLETED
          -> downstream tasks resolve {{tasks.<waitTaskKey>.output.<field>}}
```

## 2. Declarative `HUMAN_WAIT` Task Contract (`DagValidator`)

- `taskType`: `"HUMAN_WAIT"` (added to `DagValidator.ALLOWED_TASK_TYPES`)
- `config` (secret placeholders `{{secret:...}}` are forbidden; `{{input.*}}` and `{{tasks.<anc>.output.*}}` expressions in `prompt` are supported):
  - `waitType` *(required)*: `"APPROVAL"` or `"SIGNAL"`
  - `prompt` *(required)*: non-blank string, max 1000 chars
  - `expectedSignalName` *(required iff `waitType == SIGNAL`, forbidden for `APPROVAL`)*: `^[A-Za-z0-9._-]{2,64}$`
  - `timeoutSeconds` *(optional)*: integer in `[10, 2592000]` (10 seconds to 30 days)
  - Optional Designer binding metadata: `capabilityKey`, `capabilityVersion`

## 3. Payload Dataflow & Checkpointing

- On `APPROVE` or `SIGNAL`, `HumanWaitService.respondToWait` persists the validated user `payload` keys at the top level of `workflow_execution_tasks.output_json` (plus non-colliding metadata fields `status`, `decision`/`signalName`, `comment`, `respondedByUserId`, `respondedByEmail` via `putIfAbsent`) and marks the wait task `COMPLETED`.
- `WorkflowService.resumeExecution` includes `completedTaskOutputs` on `WorkflowExecutionRequestEvent` (backward-compatible optional map).
- `DagExecutionCoordinator` restores `completedTaskOutputs` into `outputsByTaskKey` AND writes a durable `TaskCheckpointStatus.COMPLETED` checkpoint in `workflow_task_checkpoints` so downstream tasks resolve `{{tasks.<waitTaskKey>.output.<field>}}` on both `RESUME` and subsequent crash `RECOVERY`.
- If `HUMAN_WAIT` is the final task in the DAG, `resumeExecution` still dispatches `RESUME` so `execution-service` marks coordination `COMPLETED` and emits `WorkflowCompletedEvent`.

## 4. Reject, Timeout, Cancellation & Idempotency

- **Reject / Timeout / Cancel:** Marks the corresponding `WorkflowExecutionTask` as `CANCELLED` with a sanitized reason and cancels the owning `WorkflowExecution` consistently with Step 60.
- **Duplicate / Stale Events & Atomic Pause Visibility (Updated in Step 63):**
  - `ExecutionEventConsumer.consumeWorkflowExecutionPaused` rejects stale generations (`isStaleGeneration`) and terminal executions (`CANCELLED`/`COMPLETED`/`FAILED`).
  - `HumanWaitService.createWaitFromDagNode` participates in the caller's `@Transactional` boundary (`PROPAGATION_REQUIRED`) and inserts via `HumanWaitRepository.insertPendingIfAbsent` (`INSERT ... ON CONFLICT (execution_id, COALESCE(task_key, '')) WHERE status = 'PENDING' DO NOTHING`). This ensures the `PENDING` human wait becomes visible atomically with `WorkflowExecution.status = PAUSED` (preventing premature-visibility races where an operator approves a wait before `PAUSED` commits) while keeping duplicate Kafka deliveries idempotent without aborting or rolling back the consumer transaction.
