# OrynX Step 56 — Workflow Versioning, Immutable Execution Snapshots & Designer Editing

## 1. Architecture & Immutability Model

- **`workflow_versions` (`V5__add_workflow_versioning.sql`)**: Stores immutable canonical workflow definitions (`definition_json` serialized from `DagValidator`-validated tasks, dependencies, `when` conditions, `joinPolicy`, `retryPolicy`, `timeoutMs`, `maxRetries`, `scheduledAt`, and `dependsOnWorkflowId`).
- **Database Immutability**: Enforced at both the JPA layer (`updatable = false` on `WorkflowVersion`) and PostgreSQL trigger `trg_workflow_versions_no_update` (`BEFORE UPDATE` raises an exception).
- **Monotonic Version Numbering**: `UNIQUE (workflow_id, version_number)` (`uk_wf_versions_wf_num`) with `CHECK (version_number >= 1)` (`chk_wf_versions_num`). New versions are allocated inside a pessimistic `FOR UPDATE` workflow lock in `WorkflowService.updateWorkflow`.
- **Single Source of Truth**: Rather than duplicating DAGs into a separate `workflow_execution_snapshots` table, `workflow_executions` pins `version_id` and `version_number` directly to the immutable `workflow_versions` row.
- **Migration Strategy (`V5`)**: Backfills existing Tier1 `workflows` and `workflow_tasks` into `version_number = 1` and binds existing `workflow_executions` rows to `version_number = 1` without altering existing workflow, task, or execution IDs.

## 2. API Contracts

| Method & Path | Purpose | Concurrency / Auth |
|---|---|---|
| `POST /api/v1/workflows` | Creates workflow + immutable `v1` | Owner `userId` |
| `PUT /api/v1/workflows/{id}` | Validates DAG, creates `v(N+1)`, updates `currentVersion` | Requires `expectedVersion`; returns `409 Conflict` (`WorkflowVersionConflictException`) on stale version |
| `GET /api/v1/workflows/{id}/versions` | Lists version metadata (`current` flag, `taskCount`) without full payloads | Owner `userId` |
| `GET /api/v1/workflows/{id}/versions/{versionNumber}` | Returns canonical definition for a specific historical version | Owner `userId` |
| `PATCH /api/v1/workflows/{id}/start?versionNumber=` | Starts `CREATED` workflow pinned to requested or current version | Owner `userId` |
| `POST /api/v1/workflows/{id}/executions` | Starts a new execution (`CREATED`/`COMPLETED`/`FAILED`/`CANCELLED`) pinned to requested or `currentVersion` | Owner `userId` |

## 3. Execution, Retry & Recovery Pinning

- **Dispatch**: `WorkflowExecutionRequestEvent` carries `versionId`, `versionNumber`, and the canonical `tasks` from the pinned `WorkflowVersion`.
- **Retry (`WorkflowService.retryWorkflow`)**: Resolves the prior execution's `versionId`/`versionNumber` (never `workflow.currentVersionId`) and dispatches the pinned version's tasks with incremented `executionGeneration`.
- **Resume (`WorkflowService.resumeWorkflow`)**: Resolves the execution's pinned `versionId` while preserving completed task checkpoints.
- **Worker Coordination & Recovery (`execution-service`)**: `V3__add_version_to_coordination.sql` records `version_id` and `version_number` on `workflow_execution_coordination`. `ExecutionRecoveryScanner` recovers abandoned executions from `payload_json`, preserving the original pinned `versionId`, `versionNumber`, and `tasks`.

## 4. Frontend Designer Editing, History & Export/Import

- **Designer (`/designer?workflowId={id}&version={n}`)**: Loads existing workflows/versions into a local working copy (`useDesignerStore`), displays version selector & dirty state, saves new immutable versions with `expectedVersion`, and handles `409 Conflict` with `"Reload Latest"`.
- **Workflow Detail (`/workflows/[id]`)**: Displays `v{currentVersion}` badge, `"Edit in Designer"`, `Versions` tab, `v{versionNumber}` per execution in `ExecutionHistoryPanel`, and renders historical execution graphs from the pinned `WorkflowVersion` definition.
- **JSON Export/Import**: `exportWorkflowDraftToJson` strips raw secrets/JWTs while preserving `{{secret:...}}` placeholders; `parseAndValidateWorkflowImportJson` validates schema, task types, dependencies, and DAG acyclicity before loading into a working draft.
