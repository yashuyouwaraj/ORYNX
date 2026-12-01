# Step 57 — Durable Recurring Scheduling & Temporal Execution

## Overview
Step 57 introduces a persistent, timezone-aware, distributed recurring scheduling subsystem in `orchestrator-service`, exposed through `gateway-service` (`/api/v1/schedules/**`) and integrated into the Next.js `/schedules` and `/schedules/[id]` UI.

Legacy one-time workflow scheduling (`workflows.scheduled_at` via `WorkflowScheduler`) remains intact for Tier 1 backward compatibility.

## Architecture & Database Schema
- **Migration**: `services/orchestrator-service/src/main/resources/db/migration/V6__add_durable_scheduling.sql`
  - `workflow_schedules`: stores recurring schedule definitions (`schedule_type`, `cron_expression`, `timezone`, `enabled`, `paused`, `next_fire_at`, `last_fire_at`, `version_policy`, `pinned_version_number`, `missed_fire_policy`, `concurrency_policy`, `schedule_generation`, `version`, `claimed_by`, `claim_token`, `claim_expires_at`, `created_at`, `updated_at`).
  - `schedule_executions`: stores per-slot dispatch audit records (`schedule_id`, `workflow_id`, `execution_id`, `resolved_version_id`, `resolved_version_number`, `scheduled_fire_at`, `actual_dispatch_at`, `scheduler_lateness_ms`, `dispatch_status`, `missed_fire_handled`, `failure_reason`, `schedule_generation`, `logical_dispatch_key`, `dispatched_by_instance`, `created_at`) with unique constraint `uk_sched_exec_logical_key` (`schedule_id:scheduled_fire_at`).
- **Schema Invariants**: `OrchestratorSchemaInvariantVerifier` verifies `workflow_schedules`, `schedule_executions`, and `uk_sched_exec_logical_key` at startup.

## Temporal & DST Engine
- `CronScheduleCalculator` (`com.orynx.orchestrator.schedule.CronScheduleCalculator`):
  - Supports 6-field Spring cron (`second minute hour day-of-month month day-of-week`) and normalizes 5-field Unix cron by prepending `0 `.
  - Enforces strict IANA timezone IDs (`ZoneId.getAvailableZoneIds()`), rejecting blank or non-IANA fixed offsets.
  - Advances monotonically in UTC across DST spring-forward gaps and fall-back overlaps.

## Distributed Claiming, Fencing & Idempotency
- `WorkflowScheduleRepository.findDueAndClaimableForUpdateSkipLocked(...)`: PostgreSQL `FOR UPDATE SKIP LOCKED` query claiming due schedules (`next_fire_at <= :nowMs`) or expired leases (`claim_expires_at <= :nowMs`).
- `DurableScheduleDispatcher`:
  - Assigns `claim_token` + `claim_expires_at` lease in an isolated `REQUIRES_NEW` transaction.
  - Verifies `enabled`, `!paused`, `claim_token`, and `schedule_generation` fence before dispatching.
  - Isolates `workflowService.startExecution(...)` in `REQUIRES_NEW` so slot failures record `FAILED` audit rows without poisoning the outer dispatch transaction.
  - Enforces `uk_sched_exec_logical_key` (`scheduleId:scheduledFireAt`) idempotency.
- **Policies**:
  - Version: `PINNED_VERSION` vs `CURRENT_VERSION_AT_FIRE_TIME`.
  - Missed-fire: `SKIP`, `CATCH_UP_ONCE`, `CATCH_UP_ALL` (bounded by `maxCatchUpFires` & `catchUpWindowMs`).
  - Concurrency: `ALLOW`, `FORBID_OVERLAPPING`, `SKIP_IF_RUNNING`.
- **Observability**: `SchedulerMetrics` exports Micrometer counters/timers (`orynx.scheduler.polls`, `claims`, `reclaims`, `dispatches.success/failure`, `missed_fires`, `concurrency_skips`, `duplicates_prevented`, `lateness`).

## API & Gateway Routing
- `ScheduleController` (`/api/v1/schedules`):
  - `POST /api/v1/schedules`, `GET /api/v1/schedules`, `GET /api/v1/schedules/{scheduleId}`, `PUT /api/v1/schedules/{scheduleId}` (optimistic lock `expectedVersion` -> `409 Conflict` on mismatch), `DELETE /api/v1/schedules/{scheduleId}`
  - Lifecycle: `POST /{pause|resume|enable|disable}`
  - Inspection: `GET /{scheduleId}/executions`, `GET /{scheduleId}/next-fire`, `GET /preview`
- `gateway-service`: `routes[16]` (`orchestrator-schedules`) routes `/api/v1/schedules/**` to `orchestrator-service`.

## Frontend Integration
- `frontend/src/types/workflow.ts` & `frontend/src/services/api.ts`: typed schedule DTOs and API functions.
- `frontend/src/components/schedules/SchedulesView.tsx` & `ScheduleDetailView.tsx`: recurring schedule list, cron + IANA timezone creation dialog with live `/preview`, lifecycle controls, edit modal, and paginated dispatch history.
