# ORYNX Phase 1 Automation Trigger Audit and Connector Roadmap

**Date:** 2026-12-12
**Baseline:** `main` at `5b131ea9134088a312e0f0f77c159657268618cd`
**Repo:** `D:/Full Stack/Project/OrynX`
**Scope:** End-to-end audit of Phase 1 triggers (manual, schedule, webhook, form, workflow chain, HTTP request/response), frontend/API/storage behavior, and readiness for Phase 2 provider connectors.
**Status:** Read-only audit. No production code, migration, or configuration was changed. This document and a pointer file were added, unstaged.

---

## 1. Executive summary

Phase 1 is **functionally broad but not production-safe at the durability boundary**. Manual runs, cron schedules, generic webhooks, public forms, and workflow chaining all have working APIs, persistence, gateway routing, and UI. However, two ingress paths can permanently lose a trigger after a process crash:

1. **Webhook delivery loss (High):** a delivery is committed as `ACCEPTED` before `startExecution`; if the process dies in between, every redelivery is reported as `DUPLICATE` with `executionId=null`, and nothing ever dispatches it. `webhook_deliveries` has no lease, attempt, or retry columns.
2. **Schedule fire loss (High):** `schedule_executions` is reserved as `CLAIMED` before `startExecution`; a crash leaves that unique logical slot occupied forever. No recovery pass exists, so the crashed fire is permanently lost even though later fires proceed.

Form submissions and workflow chaining already use the correct durable pattern (claim, lease, retry/backoff, crash recovery) and are covered by passing crash-injection tests. The webhook and schedule paths should be brought up to that standard before connectors multiply ingress volume.

Phase 2 connectors are **not ready to start end-to-end**:
- There is no OAuth2 flow, connection/consent model, token refresh, subscription lifecycle, provider webhook adapter, event normalization layer, connector catalog, or connector UI.
- The generic webhook verifier requires `X-Webhook-Timestamp` and a signature over `timestamp.body`. GitHub sends `X-Hub-Signature-256` over the raw body only, so GitHub cannot be connected without a provider-specific verifier.
- Secrets are already strong (AES-256-GCM, server-side, per user) and `HTTP_CALL` can resolve them, but only as static key/value secrets, not provider connections with scopes, expiry, and refresh.

**Recommended next milestone:** **Slice 1C - Trigger Dispatch Durability and Provenance** (orchestrator-only, additive `V18`, no new service, no parallel engine). It fixes webhook and schedule loss, adds execution idempotency keys to both paths, normalizes trigger provenance, extends startup schema invariants, and adds the missing tests. Phase 2 connector work should not begin until this is merged.

---

## 2. Evidence and agent transparency

| Stage | Agent | Session | Model | Result |
|---|---|---|---|---|
| Architecture audit | `architect` | `ses_d9653c053ffewghYwZigJCrn1R` | `opencode/deepseek-v4.1-flash-free` | Completed and used |
| Backend audit | `senior-coder` | `ses_d9653c053ffdrfaCl4oby41nnW` | `nvidia-second/moonshotai/kimi-k3.1-pro` (config later changed to `nvidia-second/nvidia/nemotron-3-ultra-550b-a55b`) | **Blocked:** queue timeout, then NVIDIA HTTP 429. No output. Backend evidence completed directly by Build. |
| Frontend/gateway audit | `fast-coder` | `ses_d96443b51ffewJg4rTYY1NvP1C` | `opencode/nemotron-3.5-lightning-free` | Completed and used after reconciliation. It violated read-only by creating `audit_report.md` and overclaimed completeness; that file is now a pointer to this report. |
| Independent tests | `tester` | `ses_d96443b51ffdmv2l53ZZYmpjqS` | `opencode/mimo-v2.6-flash-free` | Completed. 99 targeted tests passed (35 frontend + 38 orchestrator + 19 gateway + 7 idempotency). |
| Code review | `code-reviewer` | see final handoff | `nvidia/mistralai/mistral-large-4-1t-a52b` | Attempted after this document; result recorded in the final response. |

**Limits:**
- The roadmap file at `C:\Users\AMANY\Downloads\ORYNX_AUTOMATION_INTEGRATION_ROADMAP (1).md` is outside the agent sandbox. The architect could not read it; Phase 1 scope was reconstructed from migrations `V15`-`V17`, prior reports, and code. Build used the scoped summary in the task.
- No shared or deployed database was queried. The deployment state of `V17` is **NOT VERIFIED**.
- Full repository suites were not run. Stale surefire reports from a prior day show unrelated integration failures (Redis/Kafka), not caused by this audit.
- Per provider policy, the NVIDIA 429 was not bypassed by switching providers or tight retrying.

---

## 3. Service ownership and architecture

| Owner | Trigger-related artifacts |
|---|---|
| **gateway-service** | Routes `/api/v1/workflows/**`, `/schedules/**`, `/webhooks/**`, `/forms/**` to orchestrator. JWT filter exempts `webhooks/ingest/`, `forms/public/`, `forms/submit/`. Rate-limit tiers `webhook_ingest` and `form_submit`. Correlation filter. |
| **auth-service** | JWT issuance/validation, revocation. No trigger knowledge. |
| **orchestrator-service** | All trigger policy, persistence, dispatch, facade, and provenance. Schedule (`DurableScheduleDispatcher/Poller`), webhook (`WebhookService`, ingress), form (`FormTriggerService`, `FormSubmissionStore/Poller`), chain (`WorkflowChainDispatcher/Store/Poller`), secrets, manual start, outbox. |
| **execution-service** | Consumes `workflow-execution`, leases/fences execution, runs DAG handlers. No trigger logic. |
| **planning / memory / realtime** | Not in the trigger path. Realtime consumes published execution events. |

**End-to-end path**

```text
external ingress
  -> gateway (JWT exemption + rate limit)
  -> orchestrator trigger ingress (verify/claim/dedup)
  -> WorkflowService.startExecutionInternal (execution + tasks + version snapshot + outbox, one TX)
  -> orchestrator_outbox_events -> OrchestratorOutboxRelay -> Kafka workflow-execution
  -> execution-service lease/fence -> DagExecutionCoordinator -> task handlers
  -> execution_outbox_events -> Kafka
  -> orchestrator ExecutionEventConsumer -> execution/task/event tables
  -> query APIs + STOMP/WebSocket
```

**Retired:** `task-engine-service` and `observability-service` appear only in documentation; no active trigger code path.

---

## 4. Trigger capability matrix

| Capability | Classification | Evidence and gaps |
|---|---|---|
| **Manual run** | **Implemented; UI gap** | `POST /api/v1/workflows/{id}/executions` accepts optional `Idempotency-Key` and returns the existing execution on replay. Frontend `startWorkflowExecution` does **not** send the header (`frontend/src/services/api.ts:585`), so double-clicks create duplicate executions. |
| **Cron schedule** | **Implemented; durability defect** | Full CRUD, pause/resume, enable/disable, next-fire preview, generation/claim fencing, multi-instance tests. Crash after `CLAIMED` reservation strands the slot. Also coexists with a legacy one-shot scheduler. |
| **Webhook** | **Implemented; durability defect** | Generic HMAC + timestamp verification, replay window, unique `(trigger_id, delivery_id)`, delivery history, enable/disable/delete. No update endpoint. Crash after `ACCEPTED` loses the delivery permanently. |
| **Form submission** | **Implemented; durable** | Public schema and submit endpoints, idempotency key, field validation, honeypot, claim/lease/retry store, poller, crash-recovery tests, submission history. No update endpoint. Missing from startup schema verifier. |
| **Workflow chain** | **Backend implemented; UI missing** | `dependsOnWorkflowId` + `autoTriggerOnDependency`, `WORKFLOW_CHAIN` provenance, depth limit (default 5), cross-owner skip, durable claim/lease/retry, crash tests. No designer field for `autoTriggerOnDependency`; `WORKFLOW_CHAIN` is not in the trigger panel. Missing from verifier. |
| **HTTP request/response trigger** | **Missing** | No `/api/v1/triggers` endpoint. The facade is GET-only. `HTTP_CALL` is a DAG task, not an inbound trigger. |
| **Unified trigger API** | **Read-only facade** | `GET /api/v1/workflows/{workflowId}/triggers` aggregates schedules, webhooks, and forms. No unified create/update/delete/activate/test-event/history. |
| **Trigger provenance** | **Partial** | Only chain sets `workflow_executions.trigger_source` (`WORKFLOW_CHAIN`). Manual, schedule, webhook, and form leave it null; webhook/schedule add no `_trigger` input metadata. |
| **Trigger config versioning** | **Identity-scoped** | Webhook/form triggers reference `workflow_id` only. Schedules have version policy/pinned version. No snapshot of trigger config with workflow versions. |
| **Test events** | **Missing** | Cron preview exists. No "send test webhook/form/connector event" API or UI. |
| **Activation state** | **Per-table** | `enabled` on webhook/form, `enabled/paused/generation` on schedules. No unified activation view or cleanup on workflow deletion. |
| **Provider connectors** | **Missing** | No OAuth, connection store, subscription lifecycle, provider adapters, or connector UI. See section 8. |

---

## 5. Detailed findings

### F1 - Webhook crash window loses deliveries (High)

`WebhookService.ingestWebhook`:
1. Inserts `webhook_deliveries` as `ACCEPTED` and commits in a new transaction.
2. Calls `workflowService.startExecution(...)`.
3. Marks `DISPATCHED` with `execution_id` in another transaction.

There is no poller, lease, or retry. If the process dies between 1 and 2:
- The row remains `ACCEPTED` with no execution.
- A provider redelivery violates `uk_webhook_delivery_idemp`, and the existing `ACCEPTED` row is returned as `DUPLICATE` with `executionId=null`.
- No code reclaims `ACCEPTED`. Grep found only the insertion site; no `findByStatus` or reaper.

`webhook_deliveries` (schema introduced around `V10`) has no `attempt_count`, `max_attempts`, `next_attempt_at`, `locked_by`, or `locked_until`.

**Impact:** silent trigger loss; ambiguous duplicate response; no operator recovery except manual DB intervention.

### F2 - Schedule slot orphaned after crash (High)

`DurableScheduleDispatcher` reserves `schedule_executions` as `CLAIMED` in TX2, starts the execution in TX3, and finalizes in TX4. `existsByLogicalDispatchKey` blocks a second reservation for the same `(schedule, fire time)`.

If the process dies after TX2:
- The row stays `CLAIMED` with no execution.
- The unique `uk_sched_exec_logical_key` prevents re-reservation of that logical slot forever.
- `ScheduleExecutionRepository` exposes only `findByLogicalDispatchKey`; no stale-claim recovery query exists.
- After the schedule claim lease expires (default 30s), the poller reclaims the schedule and TX5 advances `next_fire_at`, so later fires proceed. The crashed fire is permanently lost, not the whole schedule.

The existing test `Step57DurableSchedulingPostgreSqlTest.leaseReclaimFencingAndIdempotencyPreventStaleDispatch` covers stale claim tokens, not an orphaned `CLAIMED` slot.

**Impact:** a single crash silently loses one scheduled fire. Later fires continue, but the lost execution is never repaired or surfaced.

### F3 - Schedule and webhook do not pass execution idempotency keys (High, enabling fix)

`WorkflowService.startExecution` supports a key and `startExecutionInternal` returns the existing execution on a key hit (`WorkflowService.java:1636-1644`) with a race-safe lookup. Manual, form, and chain use it. Schedule (`DurableScheduleDispatcher.java:399`) and webhook (`WebhookService.java:260-264`) call the 4-/3-argument overloads, so the key is `null`.

Without a per-fire/per-delivery key, a recovery pass cannot safely re-dispatch without risking a duplicate execution. Adding keys is additive and backward compatible because the unique index is partial (`V15`).

### F4 - Provenance is inconsistent (Medium)

`workflow_executions.trigger_source` is `VARCHAR(32)` and is populated only with `WORKFLOW_CHAIN` (`WorkflowService.java:1578`). Manual, schedule, webhook, and form executions are indistinguishable except by side tables. Form/chain add `input._trigger`; webhook/schedule do not. Analytics, audit, and connector debugging cannot reliably attribute executions.

### F5 - Startup schema invariants omit Phase 1 slices (Medium)

`OrchestratorSchemaInvariantVerifier` verifies `webhook_triggers`/`webhook_deliveries` but omits:
- `form_triggers`, `form_submissions`
- `workflow_chain_dispatches`
- `uk_workflow_executions_wf_user_idem_key` (V15)
- the form/chain unique constraints and status checks

A deployment that silently drops `V15`-`V17` artifacts can start successfully and fail at runtime. No test asserts the V15 index in a real database.

### F6 - No update/rotation API for webhook and form triggers (Medium)

Both controllers expose create, enable, disable, and delete only (`WebhookTriggerController`, `FormTriggerController`); no `PUT`/`PATCH`. The UI "edits" by deleting and recreating. That changes trigger IDs, breaks delivery/submission history continuity, and makes secret rotation destructive. Schedules do have `PUT /api/v1/schedules/{id}`.

### F7 - Designer and manual-run gaps (Medium/Low)

- Trigger panel supports MANUAL, SCHEDULE, WEBHOOK, FORM, but not workflow chain.
- Backend `autoTriggerOnDependency` has no frontend type/UI.
- Manual run does not send `Idempotency-Key`.
- No general test-event action (only cron preview).
- No unified history view; history is split across schedules, webhooks, forms, and the workflow detail page.
- No HTTP trigger UI because no backend exists.

### F8 - Dual scheduling paths (Medium)

`WorkflowScheduler` still runs `@Scheduled(fixedDelay = 10000)`, claims due one-shot `workflows.scheduled_at` rows via `claimScheduledWorkflow`, and calls `startWorkflow`. It coexists with `DurableSchedulePoller`/`DurableScheduleDispatcher` for `workflow_schedules`. This is a second activation path with different semantics, idempotency, and observability. It should be retired or explicitly bridged to durable schedules.

### F9 - API documentation is stale (Low)

`docs/API_ENDPOINTS.md` is 100 lines and documents only auth/workflow basics. It omits schedules, webhooks, forms, trigger facade, and chain configuration.

### F10 - Trigger configuration is not versioned (Medium, architectural)

Webhook and form triggers reference workflow identity, not a workflow version. Changing a workflow can change trigger behavior without a trigger-config snapshot. This may be acceptable for Phase 1, but it is a reproducibility gap for Phase 2 connectors and audit.

### F11 - Generic webhook contract is not GitHub-compatible (Blocker for Phase 2)

`WebhookSecurityValidator` requires:
- `X-Webhook-Timestamp`
- `X-Webhook-Signature: sha256=<64 hex>` computed over `timestamp.body`
- `X-Webhook-Delivery` ID matching `^[A-Za-z0-9._-]{4,128}$`

GitHub sends `X-Hub-Signature-256: sha256=<hex>` over the raw body, plus `X-GitHub-Delivery` and `X-GitHub-Event`, with no timestamp header. GitHub delivery IDs are GUIDs and do match the ID pattern, and the signature format matches, but the signed content and headers differ. A provider adapter is mandatory; the generic endpoint cannot be reused as-is.

### F12 - Form terminal-failure replay is intentionally strict (Design note)

A replay of the same form idempotency key after a terminal `FAILED` submission returns `409` rather than re-dispatching. This is defensible, but operators need an explicit retry/new-key path in the UI. Schedule and webhook currently have no equivalent policy because they have no execution key at all.

### F13 - No security regression found in the trigger ingress (Positive)

- Public paths are narrowly exempted in the gateway.
- Webhook HMAC uses constant-time comparison.
- Secrets are AES-256-GCM encrypted at rest, resolved server-side, and only `HTTP_CALL` may reference them.
- Form public endpoints deliberately omit `Authorization`; gateway tests cover this.
- Cross-owner chaining is skipped rather than executed.
- No credential values are returned after creation; webhook secret is one-time and cleared from UI state.

Residual risks are durability and operational, not an observed auth bypass.

---

## 6. Storage and lifecycle findings

| Store | Key guarantees | Gap |
|---|---|---|
| `webhook_triggers` | unique `trigger_key`, enabled flag, replay window, secret version | no update/rotation API; no provider metadata |
| `webhook_deliveries` | unique `(trigger_id, delivery_id)` | no lease/attempt/retry; stuck `ACCEPTED` |
| `form_triggers` | enabled flag, public form key | no update API; absent from verifier |
| `form_submissions` | unique idempotency key, claim/lease/retry | absent from verifier |
| `workflow_schedules` | generation/claim fencing, version policy, paused/enabled | legacy one-shot scheduler overlaps |
| `schedule_executions` | unique logical dispatch key, statuses | no stale `CLAIMED` recovery; no execution key |
| `workflow_chain_dispatches` | unique parent/child pair, claim/lease/retry | absent from verifier |
| `workflow_executions` | partial unique idempotency index (V15) | index not verified at startup; webhook/schedule do not use it |
| `user_secrets` | unique `(user_id, secret_key)`, AES-256-GCM | static secrets only; no OAuth connection model |

---

## 7. Existing API surface

| Area | Endpoints |
|---|---|
| Manual | `POST /api/v1/workflows/{id}/executions` (optional `Idempotency-Key`) |
| Schedules | `POST/GET /api/v1/schedules`, `GET/PUT/DELETE /api/v1/schedules/{id}`, `POST /api/v1/schedules/{id}/{pause|resume|enable|disable}`, executions, next-fire, preview |
| Webhooks | `POST/GET /api/v1/webhooks/triggers`, `GET/DELETE /api/v1/webhooks/triggers/{id}`, `POST .../{id}/{enable|disable}`, `GET .../{id}/deliveries`, public `POST /api/v1/webhooks/ingest/{triggerKey}` |
| Forms | `POST/GET /api/v1/forms/triggers`, `DELETE /api/v1/forms/triggers/{id}`, `POST .../{id}/{enable|disable}`, `GET .../{id}/submissions`, public `GET /api/v1/forms/public/{formKey}`, `POST /api/v1/forms/submit/{formKey}` |
| Facade | `GET /api/v1/workflows/{workflowId}/triggers` |
| Chain | Configured through workflow fields, no dedicated trigger endpoint |
| HTTP trigger | **None** |

Gateway: public prefixes are `/api/v1/webhooks/ingest/`, `/api/v1/forms/public/`, `/api/v1/forms/submit/`; all other trigger APIs require JWT. Rate-limit tiers exist for `webhook_ingest` and `form_submit`.

---

## 8. Connector readiness (Phase 2 and Phase 3)

### 8.1 Readiness matrix

| Capability | State | Consequence |
|---|---|---|
| OAuth2 authorization code + callback | Missing | Gmail, Sheets, Drive, GitHub App, Slack cannot be installed self-service |
| Connection model (provider, account, scopes, expiry, refresh token, status) | Missing | No way to represent a consented external account |
| Token refresh / revocation | Missing | Long-lived connectors would break or require manual secret replacement |
| Provider webhook subscription create/renew/delete | Missing | No automatic hook registration or cleanup on trigger deletion |
| Provider signature adapters | Missing | Only the generic timestamp+HMAC contract exists; GitHub/Slack differ |
| Event normalization and filtering | Partial | Generic `eventType` + raw JSON; no provider event schema or field mapping |
| Durable ingress dispatch | Partial | Forms/chains durable; webhooks/schedules defective |
| Provider API rate-limit handling | Missing | Gateway limits inbound traffic only; no outbound quota/backoff/circuit breaker |
| Connector action execution | Partial | `HTTP_CALL` with `{{secret:KEY}}`, SSRF protection, retries; no typed provider actions or pagination |
| Connector catalog / auth UI / health | Missing | No user-facing setup, consent, subscription, or error surface |
| Test events | Missing | Only cron preview |

**Assessment: LOW readiness for end-to-end provider connectors; MEDIUM for a narrow webhook-only provider slice after durability fixes.**

### 8.2 Provider notes

- **GitHub:** The best first provider because ingress is webhook-based and delivery dedup already exists. Requires a `GitHubWebhookVerifier` (raw-body HMAC-SHA256, `X-Hub-Signature-256`, `X-GitHub-Delivery`, `X-GitHub-Event`) and a subscription strategy. A self-service connector needs a GitHub App (installation, repository selection, least-privilege permissions) or OAuth App. A manual repository webhook with an encrypted signing secret is the smallest pilot but is not a self-service connector.
- **Slack:** Requires OAuth, Events API URL verification challenge, request signing (`X-Slack-Signature` over `v0:timestamp:body`), and subscription management. Closer to the generic contract than GitHub, but still needs an adapter.
- **Gmail / Sheets / Drive:** Require Google OAuth2 with refresh tokens, scopes, push notification channels (Gmail/Drive) and renewal, plus quota-aware API clients. These are the heaviest Phase 2 items.
- **Phase 3 flow nodes:** Current DAG task types are `NOOP`, `ECHO`, `TRANSFORM`, `SIMULATED`, `HTTP_CALL`, `HUMAN_WAIT`. Typed connector nodes require new task types/handlers in execution-service, capability registration, designer support, and contract tests. Prefer a generic connector-action node over one node per provider.

---

## 9. Prioritized roadmap

### M0 - Slice 1C: Trigger dispatch durability and provenance (recommended next)

**Owner:** orchestrator-service only. **Dependencies:** none. **Migration:** additive `V18`.

1. **Webhook durable dispatch**
   - Add `attempt_count`, `max_attempts`, `next_attempt_at`, `locked_by`, `locked_until` to `webhook_deliveries`.
   - Extract `WebhookDeliveryStore` modeled on `FormSubmissionStore` (claim with `FOR UPDATE SKIP LOCKED`, lease expiry, bounded attempts, terminal `FAILED`).
   - Add `WebhookDeliveryPoller` (about 2s) to redispatch claimable `ACCEPTED` rows.
   - Pass `webhook:{triggerId}:{sha256(deliveryId)[:32]}` as the execution idempotency key. The raw delivery ID may be 128 characters and `idempotency_key` is `VARCHAR(128)`, so hash/truncate it rather than concatenating the raw value (which could exceed 128 and be rejected).
   - Keep duplicate external delivery responses idempotent. A synchronous redelivery while the first row is still pending may return `DUPLICATE` with `executionId=null`; exactly-once is guaranteed by the execution key and the poller's eventual `execution_id`, not by that immediate response.
   - Keep `ACCEPTED` as the pending state and avoid new status values if possible. If `RETRY_WAIT`/`DEAD_LETTERED` is added, `V18` must also drop and recreate `chk_webhook_delivery_status` and update `OrchestratorSchemaInvariantVerifier` in the same change, or startup will fail on an unexpected CHECK token.
2. **Schedule orphan recovery**
   - Pass `schedule:{scheduleId}:{scheduledFireAt}` as the execution idempotency key (well under 128 characters).
   - Add a dispatch lease (for example `dispatch_lease_until`) or a conservative stale threshold on `CLAIMED`.
   - Add a recovery pass that only selects *expired* `CLAIMED` rows, fences on `schedule_generation` and claim token, and treats `DISPATCHED`/terminal rows as no-ops. Re-invoke `startExecution`; the execution key makes replay safe, then finalize TX4 and advance `next_fire_at`.
   - Recovery must not race a live dispatcher: skip rows younger than the lease, and rely on the execution key plus generation fencing if two instances still overlap.
3. **Provenance**
   - Set `trigger_source` for MANUAL, SCHEDULE, WEBHOOK, FORM_SUBMISSION, WORKFLOW_CHAIN.
   - Add uniform `input._trigger = {source, triggerId, externalId}` without breaking existing inputs. Do not clobber a user-supplied `_trigger` key; reserve it or reject conflicts explicitly.
4. **Invariants and tests**
   - Extend `OrchestratorSchemaInvariantVerifier` with `form_triggers`, `form_submissions`, `workflow_chain_dispatches`, their unique constraints/checks, and `uk_workflow_executions_wf_user_idem_key`.
   - Add crash-injection tests: webhook accepted-then-crash, schedule claimed-then-crash, duplicate replay returns the same execution, stale lease exhaustion.
5. **Docs**
   - Add a trigger section to `docs/API_ENDPOINTS.md` (schedules, webhooks, forms, facade, provenance).

**Acceptance criteria**
- Kill orchestrator between webhook claim and dispatch: poller delivers exactly once, sets `execution_id`, and a provider retry does not create a second execution.
- Kill orchestrator between schedule `CLAIMED` and dispatch: recovery dispatches exactly once and advances `next_fire_at`.
- Replaying any execution idempotency key returns the pre-existing execution.
- Every new execution has a non-null `trigger_source`.
- Startup fails if a V15-V17 table, index, or check is missing.
- Targeted orchestrator tests pass, including new crash tests.

**Compatibility:** additive schema, no data loss, no rollback drain. The main risk is double-dispatch during recovery; the execution idempotency index plus skip-locked claim and lease fencing must be enforced together.

### M1 - Phase 1 completion

- Add webhook/form update and secret-rotation endpoints; preserve trigger IDs.
- Add manual-run `Idempotency-Key` in the frontend (generate per user action, reuse on retry).
- Add chain configuration to the designer (`dependsOnWorkflowId`, `autoTriggerOnDependency`) and show `WORKFLOW_CHAIN` in trigger surfaces.
- Decide and implement the HTTP request/response trigger, or explicitly defer it with a documented decision.
- Add test-event APIs (webhook test delivery, form test submission, schedule dry-run).
- Retire or bridge `WorkflowScheduler` to the durable schedule engine.
- Add unified trigger history and delivery/submission recovery states to the facade/UI.
- Document trigger config versioning policy.

### M2 - Phase 2 connector foundation and first vertical slice

1. Connection domain: `connector_connections` (provider, user, external account, scopes, encrypted refresh token reference, status, expiry), OAuth callback endpoints, token refresh/revocation, audit events.
2. Provider adapter SPI: signature verification, event normalization, subscription create/renew/delete, health check, rate-limit/backoff policy.
3. Connector catalog + auth UI + subscription status/error surface.
4. First vertical slice: **GitHub `issues.opened`**
   - GitHub App (preferred) or manual repository webhook pilot.
   - Dedup by `X-GitHub-Delivery`; normalize to `{provider, event, action, repository, issue, sender}`.
   - Store connection and subscription; delete subscription on trigger/workflow deletion.
   - Test event endpoint and delivery history.
5. Then Slack (Events API), then Google (Gmail/Drive push + Sheets polling/actions).

### M3 - Phase 3 flow nodes

- Generic connector-action task type with typed input/output and credential reference.
- Provider-specific nodes only where the generic action is insufficient.
- Designer node palette, schema validation, retries/timeouts, and contract tests.
- No parallel execution engine; reuse the existing DAG, outbox, and execution-service handlers.

---

## 10. Verification evidence

Commands run by `tester` (all passed):

| Suite | Command | Result |
|---|---|---|
| Frontend trigger/forms/webhook | `node --test tests/slice2-trigger-configuration.test.ts tests/slice2-trigger-integration.test.ts tests/trigger-form-validation.test.ts tests/forms.test.ts tests/step62-hitl-webhooks.test.ts` (frontend) | **35 pass / 0 fail** |
| Frontend types | `npm run typecheck` | **exit 0** |
| Orchestrator trigger PG/unit | `.\mvnw.cmd -B test -Dtest=FormTriggerPostgreSqlTest,WebhookTriggersPostgreSqlTest,WorkflowTriggerFacadePostgreSqlTest,WorkflowTriggerFacadeControllerTest,WorkflowTriggerFacadeServiceTest,Step57DurableSchedulingPostgreSqlTest,Step57CronTimezoneDstTest,WorkflowChainingPostgreSqlTest,WorkflowChainUnitTest` | **38 tests, 0 failures/errors** |
| Gateway auth/correlation/rate limit | `.\mvnw.cmd -B test -Dtest=CorrelationIdFilterTest,GatewayCorsTest,GatewayRateLimitTest,FormGatewaySecurityAndRateLimitTest` | **19 tests, 0 failures** |
| Execution idempotency | `.\mvnw.cmd -B test -Dtest=WorkflowExecutionIdempotencyPostgreSqlTest,WorkflowServiceIdempotencyUnitTest` | **7 tests, 0 failures** |

Testcontainers PostgreSQL ran successfully (Docker available); no shared database was touched. Maven wrapper shells returned exit code 1 despite `BUILD SUCCESS`; per-class surefire reports confirm the counts. Untested gaps: webhook `ACCEPTED` crash/replay, schedule orphaned `CLAIMED` recovery, schema verifier coverage for V15-V17, and `FormSubmissionDispatcher` as a standalone unit.

---

## 11. Blockers, unknowns, and risks

1. **NVIDIA HTTP 429** blocked the Senior Coder stage. No provider switch. Backend evidence is from direct code inspection plus the architect and tester.
2. **Roadmap not readable by the architect** (outside sandbox). Phase 1 scope is reconstructed; confirm the roadmap assumptions before committing M1 scope.
3. **Deployment state of V17 is unknown.** Do not assume form tables exist in any shared environment until `flyway_schema_history` and the verifier are checked.
4. **Shared/staging databases were not inspected.** Findings are code/schema-level.
5. **No update API for webhook/form** is a product gap, not a data-loss bug, but it blocks safe secret rotation.
6. **Test suite caveat:** stale prior-day failures in unrelated Redis/Kafka integration tests were not re-run; they are not evidence against this audit.
7. **Connector scope risk:** starting GitHub/Gmail before M0 would build on an ingress path that can lose deliveries. Sequence M0 first.

---

## 12. Recommendation

Approve and implement **M0 / Slice 1C** exactly as scoped: orchestrator-only, additive migration, no new engine, no gateway or execution-service changes. Treat webhook and schedule durability as release blockers for Phase 2. Then complete the small Phase 1 UX/API gaps in M1, and only then start the Phase 2 connector foundation with GitHub `issues.opened` as the first vertical slice.
