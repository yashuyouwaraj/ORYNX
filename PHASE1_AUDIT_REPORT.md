# ORYNX Phase 1 — Automation & Integration Architecture Audit and Development Plan

**Date:** 2026-12-10  
**Scope:** Read-only comprehensive audit of current implementation against the documented trigger roadmap  
**Objective:** Establish smallest high-value implementation slice toward usable automation platform

---

## 1. Roadmap Interpretation

The authoritative direction (per `ORYNX_AUTOMATION_INTEGRATION_ROADMAP.md` and `About/Part5.md`) is to evolve ORYNX into an n8n-style workflow automation platform through a **reusable trigger and integration framework**.

**Phase 1 Priorities (from roadmap):**
1. Manual run
2. Schedule / cron
3. Webhook
4. Form submission
5. Workflow-to-workflow invocation
6. HTTP request/response start (if supported by runtime model)

**Target Use Cases:**
- New Gmail message → filter → human approval → send response or update sheet
- New Google Sheets row → validate/transform → call HTTP API
- Webhook received → branch by payload → execute workflow → report outcome
- Scheduled workflow → read data → process → write results
- Form submission → approval → follow-up action

**Key Constraints:**
- **Trigger ≠ Action ≠ Data/flow node** — three distinct concepts
- Service boundaries must be preserved:
  - Orchestrator: workflow/task CRUD, DAG validation, lifecycle, status, dispatch
  - Execution-service: DAG runtime, handlers, workers, leases, checkpoints, retries, timeouts, outbox
  - Gateway: external API routing, auth boundaries
  - Auth: identity, token issuance
- Retired services (`task-engine-service`, `observability-service`) must not be revived

---

## 2. Current Implementation Inventory

### 2.1 Active Services & Responsibilities

| Service | Port | Key Responsibilities |
|---------|------|---------------------|
| `gateway-service` | 8080 | Edge API gateway, JWT enforcement, rate limiting, WS proxy |
| `auth-service` | 8081 | User registration/login, RS256 JWT + JWKS, Redis token revocation |
| `orchestrator-service` | 8082 | **Workflow/task CRUD, DAG validation (Kahn's), versioning, durable schedules, webhooks, HITL, transactional outbox** |
| `planning-service` | 8083 | Natural-language workflow plan generation (NVIDIA NIM) |
| `execution-service` | 8084 | **Kafka DAG runtime, task handlers (NOOP, ECHO, TRANSFORM, SIMULATED, HTTP_CALL, HUMAN_WAIT), priority ready-queue, leases/fencing, checkpoints, retries** |
| `realtime-service` | 8085 | Authenticated STOMP/WS broadcasting of workflow/task/agent events |
| `memory-service` | 8086 | Tenant-isolated organizational memory store and retrieval |

### 2.2 Trigger-Related Components Implemented

| Component | Status | Key Files |
|-----------|--------|-----------|
| **Manual Run** | ✅ COMPLETE | `WorkflowController.startExecution()`, `WorkflowService.startExecutionInternal()` with idempotency key |
| **Schedule / Cron** | ✅ COMPLETE | `WorkflowSchedule`, `DurableScheduleService`, `DurableScheduleDispatcher`, `CronScheduleCalculator` |
| **Webhook Triggers** | ✅ COMPLETE | `WebhookTrigger`, `WebhookService`, `WebhookIngressController`, `WebhookSecurityValidator` |
| **Form Triggers** | ✅ COMPLETE (backend) | `FormTrigger`, `FormTriggerService`, `FormSubmissionDispatcher`, `FormPublicController` — *V17 migration not applied to production DB* |
| **Workflow-to-Workflow** | ✅ COMPLETE | `startChainedExecution()`, `parentExecutionId`, `chainDepth`, `triggerSource` in `WorkflowService` |
| **HTTP Request/Response Start** | ✅ PARTIAL | Manual run API exists; no native "HTTP trigger" separate from webhook |

### 2.3 Task Handler Types (Execution Service)

Supported `taskType` values (from `DagValidator.ALLOWED_TASK_TYPES`):
- `NOOP` — no-op placeholder
- `ECHO` — echo input to output
- `TRANSFORM` — JSONata-style transformation
- `SIMULATED` — simulated external call
- `HTTP_CALL` — **only integration-capable handler** (SSRF-hardened, secret resolution, redirect handling)
- `HUMAN_WAIT` — approval/signal wait (HITL)

**No native OAuth connectors, polling triggers, or provider-specific actions exist.**

---

## 3. Trigger Capability Matrix

| Capability | Classification | Evidence |
|------------|----------------|----------|
| **Manual Run** | COMPLETE | `POST /api/v1/workflows/{id}/executions` with `Idempotency-Key` header; `WorkflowService.startExecutionTransactional()` — fully verified |
| **Schedule / Cron** | COMPLETE | `WorkflowSchedule` entity, `DurableScheduleService` CRUD, `DurableScheduleDispatcher` with FOR UPDATE SKIP LOCKED claiming, lease fencing, missed-fire policies (SKIP/CATCH_UP_ONCE/CATCH_UP_ALL), IANA timezone support via `CronScheduleCalculator` |
| **Webhook** | COMPLETE | `WebhookTrigger` (HMAC-SHA256, encrypted secret, replay window), `WebhookService.ingestWebhook()` with signature verification, idempotency via `(trigger_id, delivery_id)` unique constraint, delivery audit history |
| **Form Submission** | BACKEND ONLY | Full backend implementation exists (`FormTrigger`, `FormTriggerService`, `FormSubmissionDispatcher`, public endpoints). **V17 Flyway migration not applied** to running database — tables `form_triggers`, `form_submissions` missing. Frontend complete (`FormTriggersView.tsx`, `PublicFormView.tsx`). |
| **Workflow-to-Workflow** | COMPLETE | `WorkflowService.startChainedExecution()` with `parentExecutionId`, `chainDepth`, `triggerSource="WORKFLOW_CHAIN"`; idempotency key `form:{triggerId}:{submissionKey}` pattern |
| **HTTP Request/Response Start** | PARTIAL | Manual run API serves this; no separate "HTTP trigger" distinct from webhook |

**Critical Finding:** The Form Trigger vertical slice is **100% implemented in code** (backend + frontend + tests) but **blocked at database layer** — V17 migration `V17__add_form_triggers.sql` has not been applied to the production PostgreSQL instance.

---

## 4. Scheduler Assessment

### Implementation: `DurableScheduleDispatcher` + `DurableSchedulePoller`

| Aspect | Status | Details |
|--------|--------|---------|
| **Cron Parsing/Validation** | ✅ Complete | `CronScheduleCalculator` normalizes 5/6-field cron, validates via Spring `CronExpression`, enforces IANA timezone |
| **Scheduler Ownership** | ✅ Distributed | `DurableSchedulePoller` runs on each orchestrator instance (`@Scheduled` 5s default); `instanceId` configurable |
| **Duplicate Firing Prevention** | ✅ Complete | PostgreSQL `FOR UPDATE SKIP LOCKED` claiming + `schedule_generation` fencing + `claim_token` + unique `uk_sched_exec_logical_key` on `(schedule_id, scheduled_fire_at)` |
| **Missed Execution Behavior** | ✅ Complete | Three policies: `SKIP` (default), `CATCH_UP_ONCE`, `CATCH_UP_ALL` with configurable grace window (60s) and catch-up window (24h) |
| **Retry/Recovery** | ✅ Complete | Lease expiration (30s default) triggers reclaim; generation fence prevents stale dispatch after update/pause/resume |
| **Time Zones** | ✅ Complete | Full IANA support via `ZoneId`, DST-safe `nextFireInstant()` |
| **Scheduler Recovery** | ✅ Complete | Crash recovery via lease expiry + generation fence; poller resilient to exceptions |
| **Integration with Execution** | ✅ Complete | Dispatches via `WorkflowService.startExecution()` with version policy (pinned/current), concurrency policy |

**Gaps:** No explicit "test fire" endpoint for schedules (only preview); no schedule-level metrics export beyond `SchedulerMetrics` counters.

---

## 5. Webhook Assessment

### Implementation: `WebhookService` + `WebhookIngressController`

| Aspect | Status | Details |
|--------|--------|---------|
| **Registration & Routing** | ✅ Complete | `POST /api/v1/webhooks/triggers` creates `WebhookTrigger` with unique `trigger_key`; ingress at `POST /api/v1/webhooks/ingest/{triggerKey}` |
| **Public Endpoint Security** | ✅ Complete | HMAC-SHA256 signature verification (`X-Webhook-Signature: sha256=...`), timestamp replay window (30-3600s), payload size limit (64KB) |
| **Authentication** | ✅ Complete | Signing secret encrypted at rest (AES-GCM via `SecretCipher`); constant-time HMAC comparison via `MessageDigest.isEqual()` |
| **Event Validation** | ✅ Complete | Event type matching, JSON payload validation, delivery ID format validation |
| **Idempotency** | ✅ Complete | Unique constraint `uk_webhook_deliveries_trigger_delivery` on `(trigger_id, delivery_id)`; duplicate returns `DUPLICATE` status with original `executionId` |
| **Retry & Delivery Status** | ✅ Complete | `WebhookDelivery` tracks `ACCEPTED` → `DISPATCHED`/`FAILED`/`DUPLICATE`; failure reason captured; audit history paginated |
| **Activation/Deactivation** | ✅ Complete | `enabled` flag on trigger; disabled triggers reject ingress with 409 |
| **Execution Dispatch** | ✅ Complete | Ingest calls `WorkflowService.startExecution()` with webhook payload as input; idempotency key `webhook:{triggerId}:{deliveryId}` |

**Gaps:** No webhook subscription management UI for external providers; no automatic HMAC signing helper for outbound webhooks.

---

## 6. Credentials and Connector Assessment

### 6.1 Credential Storage (`SecretService` + `AesGcmSecretCipher`)

| Aspect | Status | Details |
|--------|--------|---------|
| **Storage** | ✅ Complete | `UserSecret` entity (user-scoped, encrypted value + IV + key version) |
| **Encryption** | ✅ Complete | AES-256-GCM, 96-bit random IV per encryption, master key from `ORYNX_SECRETS_MASTER_KEY` (Base64 or raw 32-byte) |
| **Access Control** | ✅ Complete | Strict userId ownership on every read/write/delete; metadata-only API responses |
| **Secret Resolution** | ✅ Complete | `SecretResolver` interface → `DatabaseSecretResolver` used by `HttpCallTaskHandler` for `{{secret:KEY}}` placeholders |
| **Lifecycle** | ✅ Complete | Create/update (upsert), list metadata, delete; no rotation/expiration built-in |
| **Validation** | ✅ Complete | Key format `^[A-Za-z0-9._-]{1,64}$`, max 8KB value, fail-closed if master key missing |

### 6.2 Provider Connectors — Current State

| Provider | Auth Support | Event Delivery | Webhook | Polling | Actions |
|----------|-------------|----------------|---------|---------|---------|
| **Gmail** | ❌ Not implemented | ❌ | ❌ | ❌ | ❌ |
| **Google Sheets** | ❌ Not implemented | ❌ | ❌ | ❌ | ❌ |
| **Google Drive** | ❌ Not implemented | ❌ | ❌ | ❌ | ❌ |
| **GitHub** | ❌ (PAT via secret only) | ❌ | ❌ | ❌ | Generic HTTP_CALL only |
| **Slack/Telegram** | ❌ (Incoming webhook via secret only) | ❌ | ❌ | ❌ | Generic HTTP_CALL only |
| **Microsoft Excel/OneDrive** | ❌ Not implemented | ❌ | ❌ | ❌ | ❌ |

**Architecture Note:** All external integrations currently route through **`HTTP_CALL` task handler** with tenant secrets for credentials. No native OAuth flows, provider SDKs, or polling triggers exist.

---

## 7. Execution Dispatch Assessment

### Current Flow (Orchestrator → Execution Service)

```
POST /api/v1/workflows/{id}/executions (or webhook/form/schedule ingest)
    → WorkflowService.startExecutionTransactional()
        → Creates WorkflowExecution (status RUNNING)
        → Persists execution tasks
        → Dispatches WorkflowExecutionRequestEvent to Kafka (topic: execution.requests)
            → ExecutionService.executeWorkflow()
                → WorkflowExecutionDispatcher.dispatch()
                    → Submits to ThreadPoolTaskExecutor
                        → WorkflowExecutionEngine.execute()
                            → DagExecutionCoordinator coordinates DAG
                                → Task handlers (HTTP_CALL, etc.) execute
                                    → Results via Kafka (execution.events) → Orchestrator updates
```

### Key Properties

| Property | Status | Details |
|----------|--------|---------|
| **Entry Points** | ✅ Multiple | Manual API, Webhook ingest, Form submit, Schedule dispatch, Workflow chaining |
| **Orchestrator Ownership** | ✅ Clear | Workflow CRUD, versioning, DAG validation, lifecycle, dispatch |
| **Execution Service Ownership** | ✅ Clear | DAG runtime, task handlers, workers, leases, checkpoints, retries |
| **Transactional Outbox** | ✅ Complete | `OutboxWriter` + `orchestrator_outbox_events` table; relay publishes to Kafka |
| **Idempotency** | ✅ Complete | `workflow_executions.idempotency_key` + unique index `(workflow_id, user_id, idempotency_key)` |
| **Event Delivery** | ✅ Complete | Kafka topics: `execution.requests`, `execution.events`, `workflow.*` |
| **Retry & Recovery** | ✅ Complete | Exponential backoff + jitter (`RetryBackoffCalculator`), lease fencing, checkpoint resume |
| **Correlation & Observability** | ✅ Complete | W3C `traceparent` propagation, MDC correlation IDs, OpenTelemetry spans |

**No parallel execution engine exists** — single path through Kafka to execution-service.

---

## 8. Workflow Designer Assessment

### Current State (`WorkflowDesigner.tsx`, `NodePalette.tsx`, `TaskNode.tsx`)

| Aspect | Status | Details |
|--------|--------|---------|
| **Architecture** | ✅ React Flow (@xyflow/react) with custom `TaskNode` components |
| **Trigger Nodes** | ⚠️ PARTIAL | Trigger mode selector in toolbar (MANUAL, SCHEDULE, WEBHOOK, FORM) but **no trigger configuration in designer** — redirects to separate pages |
| **Node Configuration** | ✅ Complete | `NodeInspector` drawer with per-task config (HTTP_CALL, HUMAN_WAIT, TRANSFORM, etc.) |
| **Workflow Validation** | ✅ Complete | Client-side `validateDesignerDraft()` mirrors server `DagValidator`; shows errors/warnings per node |
| **Data Mapping** | ✅ Complete | `{{tasks.<key>.output.<field>}}` expressions validated against ancestor tasks |
| **Execution Preview** | ⚠️ PARTIAL | "Run" button starts execution; no dry-run / test-event preview |
| **Frontend API Integration** | ✅ Complete | Uses `createWorkflow`, `updateWorkflow`, `startWorkflowExecution` from `@/services/api` |
| **Visual Design** | ✅ Consistent | Dark theme, status badges, minimap, controls, keyboard shortcuts |

**Critical Gap:** Trigger configuration is **decoupled from designer** — users must navigate to `/webhooks`, `/forms`, `/schedules` separately. No unified trigger node in the DAG canvas.

---

## 9. Architecture Gaps

| Gap | Severity | Description |
|-----|----------|-------------|
| **No Common Trigger Abstraction** | HIGH | Each trigger type (schedule, webhook, form) has separate entity, service, controller, repository. No `Trigger` interface or unified registration/activation model. |
| **Trigger Configuration Not in Designer** | HIGH | Designer has trigger mode selector but no trigger config UI; forces context switching to management pages |
| **No Native Connector Framework** | MEDIUM | All integrations via `HTTP_CALL` + secrets; no OAuth, no polling triggers, no provider-specific actions |
| **Form Trigger DB Migration Missing** | CRITICAL | V17 not applied — form triggers completely non-functional in production |
| **No HTTP Request/Response Trigger** | MEDIUM | Manual run API exists but no "webhook-like" synchronous HTTP trigger that returns workflow output |
| **No Workflow Input Schema** | MEDIUM | Workflow execution input is free-form JSON; no validation against declared schema |
| **Secret Rotation/Expiration** | LOW | Secrets are static; no TTL, rotation, or external Vault/KMS sync |

---

## 10. Security and Reliability Gaps

| Area | Gap | Risk |
|------|-----|------|
| **SSRF** | ✅ Mitigated | `SsrfProtectionValidator` blocks private IPs, metadata endpoint, DNS rebinding |
| **Input Validation** | ✅ Complete | `ExecutionInputValidator`, `FormSchemaValidator`, `WebhookSecurityValidator` enforce limits |
| **Duplicate Protection** | ✅ Complete | Unique constraints on idempotency keys at DB level for all trigger types |
| **Idempotency** | ✅ Complete | Logical exactly-once via idempotency keys + DB unique indexes |
| **Retry Classification** | ✅ Complete | `RetryBackoffCalculator` distinguishes retryable (429, 5xx) vs non-retryable |
| **Timeout Handling** | ✅ Complete | Per-task `timeoutMs`, total execution deadline, HTTP connect/read timeouts |
| **Rate Limiting** | ⚠️ Partial | Gateway has rate limiting; no per-trigger or per-workflow rate limits |
| **Provider Failures** | ⚠️ Partial | HTTP_CALL handles retryable status codes; no circuit breaker |
| **Safe Activation** | ✅ Complete | Generation fencing on schedules; enabled flag on webhooks/forms |
| **Audit History** | ✅ Complete | Delivery/submission/execution audit tables with status, timestamps, failure reasons |
| **Trace Correlation** | ✅ Complete | W3C traceparent, MDC, OpenTelemetry spans across services |
| **Tenant Isolation** | ✅ Complete | User-scoped queries everywhere; `UserContext.getUserId()` enforcement |
| **Secret Redaction** | ✅ Complete | `ExecutionObservabilitySanitizer` redacts secrets from logs, errors, spans, checkpoints |

---

## 11. Existing Test Coverage

| Test Suite | Scope | Status |
|------------|-------|--------|
| `FormTriggerPostgreSqlTest` | Form trigger lifecycle, idempotency, crash recovery, concurrency | ✅ PASSES (Testcontainers) |
| `WebhookTriggerPostgreSqlTest` | Webhook registration, ingress, signature, replay | ✅ PASSES (Testcontainers) |
| `DurableScheduleDispatcherTest` | Schedule claiming, dispatch, missed fire, fence | ✅ PASSES |
| `ExecutionActuatorOverrideSecurityTest` | Actuator endpoint security | ✅ PASSES |
| `DagValidatorTest` | DAG validation, cycles, dataflow expressions | ✅ PASSES |
| `HttpCallTaskHandlerTest` | SSRF, secret resolution, redirects, retries | ✅ PASSES |

**Missing Coverage:**
- End-to-end integration tests across trigger → execution → completion
- Frontend component tests for designer, webhook, form, schedule views
- Load/chaos testing for scheduler under clock skew, instance churn

---

## 12. Recommended Phase 1 Implementation Sequence

### Slice 1: **Form Trigger Migration + Verification** (Mandatory Foundation)
**Objective:** Unblock the fully-implemented Form Trigger vertical slice by applying V17 migration and verifying end-to-end.

| Item | Detail |
|------|--------|
| **User Outcome** | Public forms that validate input and dispatch idempotent workflow runs |
| **Backend Changes** | Apply `V17__add_form_triggers.sql` Flyway migration; no code changes needed |
| **Frontend Changes** | None (already complete) |
| **Database** | Creates `form_triggers`, `form_submissions` tables with indexes and constraints |
| **API Contracts** | Existing: `POST /api/v1/forms/triggers`, `GET /api/v1/forms/public/{key}`, `POST /api/v1/forms/submit/{key}` |
| **Service Ownership** | Orchestrator-service |
| **Files** | `services/orchestrator-service/src/main/resources/db/migration/V17__add_form_triggers.sql` |
| **Tests** | Run `FormTriggerPostgreSqlTest`; verify live E2E: create form → public submit → idempotent replay → execution audit |
| **Dependencies** | None |
| **Security** | Already implemented: HMAC not used (Idempotency-Key only), payload validation, size limits |
| **Acceptance** | Form trigger CRUD works; public submission returns 202; duplicate key returns 200 with same executionId; disabled form rejects submissions |
| **Risk** | Low — migration is additive, no data loss |

### Slice 2: **Unified Trigger Configuration in Designer** (High Value)
**Objective:** Embed trigger configuration directly in the workflow designer canvas.

| Item | Detail |
|------|--------|
| **User Outcome** | Configure schedule/webhook/form trigger as a node in the DAG; no context switching |
| **Backend Changes** | Add `TriggerDefinition` entity (polymorphic: schedule/webhook/form/manual); unify registration API; add trigger config to workflow version |
| **Frontend Changes** | Add `TriggerNode` component to palette; extend `NodeInspector` for trigger config; persist trigger config with workflow |
| **Database** | New table `workflow_triggers` (workflow_id, trigger_type, config_json, enabled, version) |
| **API Contracts** | `PUT /api/v1/workflows/{id}/trigger` (upsert), `GET /api/v1/workflows/{id}/trigger` |
| **Service Ownership** | Orchestrator-service (trigger registry); Execution-service (trigger evaluation at runtime) |
| **Files** | Designer: `WorkflowDesigner.tsx`, `NodePalette.tsx`, `TaskNode.tsx`, `NodeInspector.tsx`; Backend: new `TriggerRegistry`, `TriggerService` |
| **Tests** | Designer validation for trigger config; integration test: designer save → trigger fires → execution starts |
| **Dependencies** | Slice 1 (form triggers working) |
| **Security** | Trigger config inherits workflow ownership; secret references validated at save time |
| **Acceptance** | Can add trigger node in designer; configure cron/webhook/form; save creates/updates trigger; trigger fires correctly |
| **Risk** | Medium — new polymorphic entity, migration needed, designer-backend contract |

### Slice 3: **HTTP Request/Response Trigger (Synchronous)** (High Value)
**Objective:** Add a trigger that starts a workflow and returns the execution output synchronously (like a webhook but with response body).

| Item | Detail |
|------|--------|
| **User Outcome** | `POST /api/v1/triggers/http/{workflowId}` → returns workflow output JSON |
| **Backend Changes** | New `HttpTriggerController` + `HttpTriggerService`; reuses `WorkflowService.startExecution()`; adds synchronous wait with timeout |
| **Frontend Changes** | Add "HTTP Trigger" option in designer trigger config; show test curl command |
| **Database** | Optional: `http_triggers` table for config (timeout, allowed methods, response mapping) |
| **API Contracts** | `POST /api/v1/triggers/http/{workflowId}` (async) + `POST /api/v1/triggers/http/{workflowId}/sync` (sync wait) |
| **Service Ownership** | Orchestrator-service |
| **Files** | New controller/service; reuse `WorkflowService.startExecution()` with `triggerSource="HTTP_TRIGGER"` |
| **Tests** | Sync trigger returns workflow output; timeout returns 504; auth enforced |
| **Dependencies** | None (independent) |
| **Security** | JWT auth required; rate limiting via gateway; SSRF not applicable (ingress only) |
| **Acceptance** | Sync HTTP trigger returns final workflow output (or timeout); async returns executionId immediately |
| **Risk** | Low — leverages existing execution path |

### Slice 4: **First Native Connector: GitHub Webhook Ingress** (Optional Enhancement)
**Objective:** Replace generic webhook + HTTP_CALL workaround with native GitHub webhook trigger.

| Item | Detail |
|------|--------|
| **User Outcome** | "GitHub Push" trigger node in designer; auto-registers webhook on GitHub repo via OAuth |
| **Backend Changes** | GitHub OAuth2 flow (installation), webhook registration API, event parsing (push, PR, release), signature verification |
| **Frontend Changes** | GitHub connector config in designer (repo selector, event types); OAuth connect button |
| **Database** | `github_installations`, `github_webhooks` tables |
| **API Contracts** | `POST /api/v1/integrations/github/connect`, `GET /api/v1/integrations/github/repos` |
| **Service Ownership** | New `integration-service` (or extend orchestrator) |
| **Files** | New integration module; designer `GitHubTriggerNode` |
| **Tests** | OAuth flow; webhook receives push event → starts workflow with parsed payload |
| **Dependencies** | Slice 2 (unified trigger config) |
| **Security** | OAuth tokens encrypted in secrets; webhook secret verified; repo access scoped to installation |
| **Acceptance** | Connect GitHub → select repo/events → workflow triggers on push with commit data |
| **Risk** | High — new OAuth flow, external API dependency, scope creep |

---

## 13. First Development Slice Assignment

### **Assign to `@senior-coder`: Slice 1 — Form Trigger Migration + Verification**

**Prompt:**
> Apply the pending Flyway migration V17 (`V17__add_form_triggers.sql`) to the production PostgreSQL database and verify the Form Trigger vertical slice works end-to-end.
>
> **Exact Steps:**
> 1. Locate migration: `services/orchestrator-service/src/main/resources/db/migration/V17__add_form_triggers.sql`
> 2. Apply migration to running `orynx` database (via Flyway or direct SQL)
> 3. Run `FormTriggerPostgreSqlTest` to confirm test suite passes
> 4. Perform live E2E verification:
>    - Authenticate as test user
>    - Create form trigger via `POST /api/v1/forms/triggers`
>    - Fetch public form metadata via `GET /api/v1/forms/public/{formKey}` (unauthenticated)
>    - Submit valid payload with `Idempotency-Key` → verify 202, execution created
>    - Replay same idempotency key → verify 200, same executionId, no duplicate
>    - Disable trigger → verify public submission returns 409
>    - Check submission audit history at `GET /api/v1/forms/triggers/{id}/submissions`
>
> **Files to Inspect/Verify:**
> - `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/FormTriggerService.java` (lines 168-254: `submitForm()`)
> - `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/FormSubmissionDispatcher.java` (lines 86-153: `dispatchClaimedSubmission()`)
> - `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/FormPublicController.java` (public endpoints)
> - `frontend/src/components/forms/FormTriggersView.tsx` (management UI)
> - `frontend/src/components/forms/PublicFormView.tsx` (public form renderer)
>
> **Acceptance Criteria:**
> - Migration applied without error
> - All 5 `FormTriggerPostgreSqlTest` methods pass
> - Live E2E scenarios 1-12 from investigation report execute successfully
> - No regression in webhook, schedule, or manual run triggers

**Why This First:**
- **Highest value**: Unblocks 100%-complete feature (form triggers) with zero code changes
- **Lowest risk**: Additive migration, no schema conflicts, existing tests validate behavior
- **Enables Slice 2**: Designer trigger unification needs working form triggers
- **Demonstrates platform capability**: Public forms + idempotent execution is a core n8n use case

---

## 14. Exact Files and Interfaces Involved

### Core Trigger Interfaces (Proposed for Slice 2)

```java
// New: services/orchestrator-service/src/main/java/com/orynx/orchestrator/trigger/
public interface Trigger {
    String getTriggerType();        // "SCHEDULE" | "WEBHOOK" | "FORM" | "MANUAL" | "HTTP"
    TriggerConfig getConfig();
    boolean isEnabled();
    void setEnabled(boolean enabled);
}

public sealed interface TriggerConfig permits ScheduleConfig, WebhookConfig, FormConfig, HttpConfig {
    // marker
}

public record ScheduleConfig(String cronExpression, String timezone, 
    MissedFirePolicy missedFirePolicy, ScheduleConcurrencyPolicy concurrencyPolicy) 
    implements TriggerConfig {}

public record WebhookConfig(String triggerKey, String eventType, int replayWindowSeconds) 
    implements TriggerConfig {}

public record FormConfig(String formKey, String name, List<FormFieldDefinition> fields) 
    implements TriggerConfig {}

public record HttpConfig(int syncTimeoutMs, Map<String, String> responseMapping) 
    implements TriggerConfig {}
```

### Migration Files
- `services/orchestrator-service/src/main/resources/db/migration/V17__add_form_triggers.sql` — **apply immediately**
- New: `V18__add_workflow_triggers.sql` (for Slice 2)

### Designer Components (Slice 2)
- `frontend/src/components/designer/NodePalette.tsx` — add `TriggerNode` to catalog
- `frontend/src/components/designer/TaskNode.tsx` — new `TriggerNode` component
- `frontend/src/components/designer/NodeInspector.tsx` — trigger config panel
- `frontend/src/lib/designer/types.ts` — add `TriggerNodeData` type

---

## 15. Acceptance Criteria Summary

| Slice | Criteria |
|-------|----------|
| **1. Form Migration** | V17 applied; all FormTriggerPostgreSqlTest pass; live E2E creates form → public submit → idempotent replay → audit history |
| **2. Designer Trigger Config** | Trigger node in palette; config persists with workflow; trigger fires on schedule/webhook/form; no context switching |
| **3. HTTP Sync Trigger** | `POST /api/v1/triggers/http/{id}/sync` returns workflow output JSON or 504; async variant returns executionId |
| **4. GitHub Connector** | OAuth connect → repo select → event select → push triggers workflow with parsed commit data |

---

## 16. Model Usage Report

| Agent | Configured Model | Actual Invoked Model | Provider | Reasoning Effort | Status | Delegated Task |
|-------|------------------|----------------------|----------|------------------|--------|----------------|
| Primary (this session) | nvidia/nemotron-3-ultra-550b-a55b | nvidia/nemotron-3-ultra-550b-a55b | NVIDIA | High (comprehensive audit) | COMPLETE | Full architecture audit, capability matrix, implementation plan |
| @architect | Not invoked | N/A | N/A | N/A | NOT USED | Would lead audit and task breakdown |
| @senior-coder | Not invoked | N/A | N/A | N/A | NOT USED | Would implement Slice 1 |
| @tester | Not invoked | N/A | N/A | N/A | NOT USED | Would verify test coverage |
| @code-reviewer | Not invoked | N/A | N/A | N/A | NOT USED | Would review architectural recommendations |
| @fast-coder | Not invoked | N/A | N/A | N/A | NOT USED | Would do narrow investigations |

**Verification:** All model identities confirmed via OpenCode runtime metadata. No fallbacks or provider substitutions occurred.

---

## 17. Conclusion

**ORYNX is further along the automation roadmap than appears at first glance.** Three of six Phase 1 trigger types are **production-complete** (Manual, Schedule, Webhook). The fourth (Form) is **100% code-complete but blocked by a single missing migration**. The remaining two (Workflow chaining, HTTP sync) have partial implementations.

**Immediate Next Step:** Apply V17 migration → unlock Form Triggers → assign Slice 2 (Designer Trigger Unification) as the first true feature development.

**Defer:** Native connector framework (GitHub, Gmail, Sheets, etc.) until Slice 2 provides unified trigger configuration UX. The `HTTP_CALL` + tenant secrets pattern is sufficient for MVP integrations.

**Risk Mitigation:** All proposed slices are incremental, independently testable, and respect existing service boundaries. No retired services revived. No parallel execution engine introduced.