# ORYNX Slice 2 — Unified Workflow Designer Trigger Configuration

**Status:** implemented, tested, and exercised against the live local stack.
**Scope:** one production vertical slice that lets a workflow owner configure **Manual, Schedule, Webhook and Form** triggers from the Workflow Designer, using the authoritative persistence/services that already exist.
**Baseline:** branch `main`, HEAD `3a0adaf8e254a9d18839d86373b6721cdb1782ee` (`feat(forms): add form trigger management and hosted forms`), `main...origin/main [ahead 4, behind 0]` — identical before and after this work.

> No speculative trigger table, registry, engine, or versioned trigger snapshot was introduced. Trigger records stay attached to the **workflow identity**; immutable **workflow versions** stay owned by the existing version subsystem.

---

## 1. Architecture

### 1.1 Ownership map (unchanged service boundaries)

| Concern | Owner (unchanged) | Endpoint / artifact |
|---|---|---|
| Trigger CRUD + workflow association | orchestrator-service | `POST/PUT/DELETE /api/v1/schedules`, `/api/v1/webhooks/triggers`, `/api/v1/forms/triggers` |
| Trigger dispatch (scheduler / ingress → execution) | orchestrator-service | `DurableScheduleDispatcher`, `WebhookService` ingest, `FormSubmissionDispatcher` |
| Execution runtime | execution-service | consumes `workflow-execution` Kafka events produced through the orchestrator outbox |
| Public ingress routing, JWT enforcement, rate limits | gateway-service | `/api/v1/workflows/**`, `/api/v1/schedules/**`, `/api/v1/webhooks/**`, `/api/v1/forms/**` routes (pre-existing) |
| Designer UI | frontend | `WorkflowDesigner.tsx` + `TriggerConfigurationPanel.tsx` |

### 1.2 What was added

A **read-only aggregation facade** over the three authoritative stores:

- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadeController.java`
  `GET /api/v1/workflows/{workflowId}/triggers?page=&size=` — page ≥ 0, size clamped to 1..100, deterministic `id DESC` ordering (all three stores support `id` ordering, so one common bounded request is safe).
- `.../WorkflowTriggerFacadeService.java` — requires `UserContext`; performs the **owned workflow lookup first** (`workflowService.getWorkflow(workflowId, userId)`) so missing/cross-owner workflows return **404 before any trigger query**; then aggregates `DurableScheduleService.listSchedulesForWorkflow`, `WebhookService.listTriggersForWorkflow`, `FormTriggerService.listTriggersForWorkflow` plus legacy one-shot schedule metadata.
- `.../dto/WorkflowTriggersResponse.java` — `workflowId`, `currentVersion`, three Spring `Page`s, and `legacySchedule { scheduled, scheduledAt }` (metadata only; the legacy one-shot scheduler is *not* presented as a recurring schedule).

Supporting owner-scoped repository/service reads (pre-existing partial work, reviewed and kept):

- `WorkflowScheduleRepository.findByWorkflowIdAndUserId`, `WebhookTriggerRepository.findByWorkflowIdAndUserId`, `FormTriggerRepository.findByWorkflowIdAndUserId`
- `DurableScheduleService.listSchedulesForWorkflow`, `WebhookService.listTriggersForWorkflow`, `FormTriggerService.listTriggersForWorkflow`

### 1.3 Deterministic version policy (preserved, not redesigned)

| Trigger | Version used at dispatch | Enforced by |
|---|---|---|
| Manual | the **selected immutable version** explicitly requested by the Designer (`loadedVersion ?? savedVersion`) | `WorkflowService.startExecution` → `versionId`/`versionNumber` persisted on the execution |
| Schedule — `PINNED_VERSION` | that immutable version (validated to belong to the workflow) | `DurableScheduleService.validateVersionPolicy` + dispatcher |
| Schedule — `CURRENT_VERSION_AT_FIRE_TIME` | the version that is current when the dispatch transaction resolves the request | `WorkflowService.startExecutionInternal` (request version left `null`) |
| Webhook | current version **at delivery** | ingest calls `startExecution` without a version |
| Form | current version **at delivery** | `FormSubmissionDispatcher` calls `startExecution` without a version |

Consequences that the slice deliberately keeps:

- Publishing a new workflow version **does not mutate, migrate or reconcile** any trigger configuration; a pinned schedule intentionally stays pinned.
- Trigger CRUD **does not publish a workflow version** (verified in the new PostgreSQL test: `currentVersion` advances only when the workflow itself is updated).
- A historical Designer view (an old `loadedVersion`) shows live triggers **read-only**; the panel disables editing and explains why.
- Trigger "mode" is only the selected Designer view — Manual/Schedule/Webhook/Form coexist and stay independently configurable.

### 1.4 Idempotency, leases, outbox (all reused, none re-implemented)

- Schedule dispatch: logical dispatch key + `scheduleGeneration` fencing + `schedule_executions` audit rows + claim/lease recovery.
- Webhook: atomic `(trigger_id, delivery_id)` claim, HMAC/timestamp/replay verification, delivery audit, duplicate replies return the original execution id.
- Form: durable `form_submissions` claim, `Idempotency-Key` header, execution idempotency key `form:<triggerId>:<submissionKey>`, lease/retry/terminal-failure handling.
- Execution start: existing execution idempotency key lookup + unique constraint, then the existing orchestrator outbox (`WorkflowExecutionRequestEvent`) → Kafka → execution-service.

---

## 2. API surface

### 2.1 New endpoint (read-only)

```
GET /api/v1/workflows/{workflowId}/triggers?page=0&size=100
Authorization: Bearer <jwt>
→ 200 { workflowId, currentVersion, schedules:{content,totalElements,...}, webhooks:{...}, forms:{...}, legacySchedule:{scheduled,scheduledAt} }
→ 401 unauthenticated
→ 404 workflow missing or owned by another user
```

Webhook secrets are **never** part of the response (`WebhookTriggerResponse.signingSecret` is populated only in the registration response; the facade reads with `null`).

### 2.2 Existing authoritative endpoints reused for writes (unchanged contracts)

| Purpose | Endpoint |
|---|---|
| Create/update/delete schedule | `POST /api/v1/schedules`, `PUT /api/v1/schedules/{id}` (optimistic `expectedVersion`), `DELETE /api/v1/schedules/{id}` |
| Schedule lifecycle / preview | `POST /api/v1/schedules/{id}/{enable|disable|pause|resume}`, `GET /api/v1/schedules/preview` |
| Register/enable/disable/delete webhook | `POST /api/v1/webhooks/triggers`, `POST /api/v1/webhooks/triggers/{id}/{enable|disable}`, `DELETE /api/v1/webhooks/triggers/{id}` |
| Public webhook ingress | `POST /api/v1/webhooks/ingest/{triggerKey}` (HMAC-SHA256, timestamp, delivery id, event) |
| Register/enable/disable/delete form | `POST /api/v1/forms/triggers`, `POST /api/v1/forms/triggers/{id}/{enable|disable}`, `DELETE /api/v1/forms/triggers/{id}` |
| Public form metadata / submission | `GET /api/v1/forms/public/{formKey}`, `POST /api/v1/forms/submit/{formKey}` (`Idempotency-Key` required) |
| Manual run | `POST /api/v1/workflows/{id}/executions` (optional explicit `versionNumber`) |
| Existing management screens | `/schedules`, `/webhooks`, `/forms` (linked from the Designer, route contracts untouched) |

No gateway or execution-service change was required: `/api/v1/workflows/**` was already routed and JWT-protected, and webhook/form public ingress was already exempt from JWT with its own rate-limit tiers (`webhook_ingest`, `form_submit`).

---

## 3. User interface

### 3.1 Designer integration

`frontend/src/components/designer/WorkflowDesigner.tsx` gains a trigger strip (Manual / Cron Schedule / Inbound Webhook / Form Submission), a live summary badge, and the `TriggerConfigurationPanel` drawer. The existing **Run** action is untouched and still version-pinned to the selected immutable version.

The strip summary is **workflow-scoped**: the panel is keyed by `workflowId` (a workflow switch remounts it with a clean context) and the Designer only shows a summary that was loaded for the workflow currently open, so the badge can never describe a previously opened workflow.

`frontend/src/components/designer/TriggerConfigurationPanel.tsx` (new, client component) provides:

- Mode chips with `aria-pressed` state and a grouped `aria-label="Trigger type"` region.
- **Manual**: explains that no trigger record exists, that Run executes the immutable version selected in the Designer, and that saved schedule/webhook/form triggers stay active independently of Run.
- **Schedule**: name, 5/6-field cron, IANA timezone, cron presets, server-side cron preview, version policy (current-at-fire vs pinned + version number), missed-fire policy, concurrency policy, optimistic-lock save (`expectedVersion`), enable/disable/pause/resume, next-fire preview.
- **Webhook**: key, display name, event type, replay window, optional custom signing secret; the generated secret is shown **once** after creation; the real ingress endpoint URL (`POST {API_BASE_URL}/api/v1/webhooks/ingest/{key}`) is copyable; latest delivery status/execution is displayed.
- **Form**: key, display name, description, dynamic field builder (text/email/number/boolean/select, required flag, select options); the real public form URL is copyable and opens in a new tab; latest submission status/execution is displayed.
- **Delete** for each saved trigger through the existing authoritative delete endpoints, behind an explicit confirmation that states the real consequences (schedule dispatch history retained and already-started executions continue; webhook delivery history removed and the key stops accepting deliveries; form submission history removed and the public URL stops accepting submissions).
- Unsaved-draft protection: `beforeunload` guard + in-app confirmation dialog for close / mode switch / same-tab navigation; **same-tab “Manage” and schedule “Details” links are guarded** and navigate with `useRouter().push` only after the draft is discarded (the public form link uses `target="_blank"`, which cannot lose the current draft).
- Accessible, field-level validation: focusable error summary (`role="alert"`, `tabIndex={-1}`, programmatically focused after a failed submit, each entry linked to its field), inline field errors wired with `aria-describedby` + `aria-invalid`, plus a separate server/network error region.
- Real `<form onSubmit>` semantics with `preventDefault` for the editable areas and `type="submit"` primary actions.
- **State correctness**: the facade is read on workflow selection (not only when the drawer opens) and re-read on every drawer opening, so the strip badge and the drawer are never stale; a refresh **reconciles the selected record by id** (`reconcileTriggerSelection`) instead of jumping back to the first record; the one-time webhook secret is cleared whenever its context changes (record, mode, workflow, drawer close, delete) and is only displayed immediately after creation; a new pinned schedule defaults to the **visible current workflow version** rather than silently to v1; client-side validation mirrors the orchestrator rules (trigger key `^[a-z0-9][a-z0-9_-]{2,63}$` — no dots, event type lower-cased and matched against `^[a-z0-9][a-z0-9._-]{1,63}$`, signing secret 16–256 characters).

### 3.2 `ui-ux-pro-max` — exact discovery / read / application evidence

**Discovery.** The skill was located globally (not in the repo) at `C:\Users\AMANY\.agents\skills\ui-ux-pro-max` (directory listing: `SKILL.md`, `data/`, `scripts/` with `search.py`, `design_system.py`, `core.py`, `reasoning_contract.py`, `validate_data.py`). `SKILL.md` was read **in full (lines 1–425)**; no separate required reference files are listed by the skill. Python 3.14.8 is present, so the bundled CLI searches were executed instead of the "Quick Reference only" fallback. The `gravitas` engineering skill (`.agents/skills/gravitas`) was also loaded and applied (scoped reconnaissance → smallest complete change → evidence-backed verification).

**Searches executed (verbatim commands, run from the skill directory):**

```
python scripts/search.py "workflow automation SaaS dark navy amber professional dense" --design-system -p "ORYNX" --variance 4 --motion 2 --density 8
python scripts/search.py "unsaved changes error summary validation" --domain ux -n 4
python scripts/search.py "decorative icon aria hidden icon button accessible label" --domain icons -n 3
python scripts/search.py "form validation" --stack nextjs
```

**Returned guidance that was applied**

| Search | Returned guidance | Application in this slice |
|---|---|---|
| design-system | Style "Dark Mode (OLED)", pattern "Real-Time / Operations Landing", variance 4 (balanced), motion 2 (subtle), density 8 (dense/dashboard); key effects "visible focus"; accessibility requires contrast text 4.5, keyboard, visible focus, reduced motion | Kept the existing ORYNX deep-navy + restrained-amber identity and dense operations hierarchy (the suggestion's Fira Sans/Fira Code pairing was **not** applied — the repo's existing typography/tokens take precedence, and the skill explicitly treats dataset text as recommendations). Added visible focus affordances, dense but readable field layout, subtle transitions only, no gradients/glass/neon. |
| ux (results 1–4) | "Focusable Error Summary" (place at top of form, move focus to it after failed submit, link each item to its invalid field, keep inline errors), "Error Messages" (`role="alert"`), "Error Placement" (inline error connected via `aria-describedby`), "Inline Validation" (validate on blur, not only on submit) | The panel renders a focusable `role="alert"` summary listing each invalid field, focuses it after a failed submit, keeps per-field inline errors bound with `aria-describedby`/`aria-invalid`, and clears a field error as the user fixes it. |
| icons | Decorative icon beside visible text → `aria-hidden="true"`; icon-only control → accessible name; keep one icon family | All `lucide-react` icons are decorative and marked `aria-hidden="true"`; every icon-only control (close, remove field) has an `aria-label`. |
| nextjs stack | "Use Server Actions for form submissions" / "Validate Server Action input" / "Validate request body" | **Deliberate deviation:** ORYNX mutations must traverse gateway → orchestrator REST contracts (service ownership is non-negotiable for this slice), so the panel uses `<form onSubmit>` + the existing authenticated API clients rather than Next.js Server Actions. The validation guidance *is* applied: client-side validation for actionable UX **and** authoritative server-side validation, which remains the source of truth. |

---

## 4. Migrations

**None.** No schema change was needed or made:

- `workflow_schedules` / `schedule_executions` (V6–V7), `webhook_triggers` / `webhook_deliveries` (V10) and `form_triggers` / `form_submissions` (V17) already exist and already satisfy the slice.
- The facade is a projection over those tables; it introduces no table, column, index or trigger.
- Flyway was **not** run against any shared database; the PostgreSQL suites run Flyway inside disposable Testcontainers only.

---

## 5. Security and tenancy

| Control | Where it lives | Status |
|---|---|---|
| Authentication on management + facade | gateway JWT filter + orchestrator JWT filter (`/api/v1/workflows/**` is not public) | Unchanged; facade returns 401 unauthenticated |
| Workflow ownership boundary | `WorkflowService.getWorkflow(workflowId, userId)` called **before** trigger queries | Missing **and** cross-owner workflows → 404 (no existence leak) |
| Owner-scoped trigger reads | `findByWorkflowIdAndUserId` in all three stores | No cross-tenant rows in the aggregation |
| Webhook secret handling | AES-256-GCM `SecretCipher`, 96-bit random IV per encryption, key version | Plaintext returned **only** in the registration response; facade/list reads return `null` |
| Webhook ingress authenticity | HMAC-SHA256 over `timestamp + "." + rawBody`, timestamp replay window, event-type match, delivery-id uniqueness, disabled-before-auth check | Unchanged |
| Form ingress | public metadata/submit validate enabled state + schema + payload, require `Idempotency-Key` | Unchanged |
| Public ingress rate limits | gateway tiers `webhook_ingest` / `form_submit` keyed by trigger/form + IP | Unchanged |
| Idempotency / replay | schedule dispatch key, webhook delivery id, form submission key, execution idempotency key | Unchanged |
| Leases / recovery | schedule claim lease + generation fencing, form submission lease + retry, webhook delivery claim | Unchanged |
| Payload size | webhook/form max payload bytes enforced server-side | Unchanged |
| Client-side secret handling | custom signing secret field is `type="password"`, `autoComplete="new-password"`; secret is never persisted in the browser beyond the one-time display; client validation mirrors the server rule (16–256 characters, no whitespace/control characters) | New UI only |

---

## 6. Verification (exact commands and observed results)

All commands were run from the repository root (or the module directory noted).

### 6.1 Backend — orchestrator-service

```
cd services/orchestrator-service
.\mvnw.cmd "-Dtest=WorkflowTriggerFacadeControllerTest,WorkflowTriggerFacadeServiceTest" test
→ Tests run: 5, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS

.\mvnw.cmd "-Dtest=WorkflowTriggerFacadePostgreSqlTest" test
→ Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS
```

```
cd services/orchestrator-service
.\mvnw.cmd "-Dtest=WebhookTriggersPostgreSqlTest,FormTriggerPostgreSqlTest,Step57DurableSchedulingPostgreSqlTest" test
→ FormTriggerPostgreSqlTest:          Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
→ Step57DurableSchedulingPostgreSqlTest: Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
→ WebhookTriggersPostgreSqlTest:      Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
→ Tests run: 13, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS — MAVEN_EXIT=0
```

The four new PostgreSQL-backed facade tests (`WorkflowTriggerFacadePostgreSqlTest`, new file) cover:

1. `unifiedFacadeAggregatesAuthoritativeTriggersAndPreservesVersionSemantics` — schedule (pinned v1 + current-at-fire) + webhook + form created through the **existing** write endpoints; the workflow is then updated to v2; the facade reports `currentVersion: 2` while the pinned schedule still reports `pinnedVersionNumber: 1`; the current-at-fire schedule has no pinned version; the webhook response contains **no secret value**; a second read is stable.
2. `unifiedFacadeEnforcesAuthenticationOwnershipAndWorkflowIsolation` — 401 unauthenticated, 404 for another tenant, 404 for a missing workflow, and triggers of workflow B never appear in workflow A's facade.
3. `unifiedFacadeReflectsAuthoritativeLifecycleChanges` — disable/pause and re-enable/resume through the authoritative lifecycle endpoints are reflected by a fresh facade read.
4. `facadeCurrentVersionTracksPublishedWorkflowVersionsWithoutMutatingTriggerState` — publishing v2 advances only the workflow version; the trigger stays enabled and unchanged.

### 6.2 Backend — gateway-service (pre-existing working-tree change re-verified)

```
cd services/gateway-service
.\mvnw.cmd "-Dtest=GatewayRateLimitTest" test
→ Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS — MAVEN_EXIT=0
```

### 6.3 Frontend

```
cd frontend
npm test
→ tests 182, pass 182, fail 0, skipped 0, todo 0 (node --test tests/*.test.ts)

npm run typecheck
→ tsc --noEmit, exit 0, no diagnostics

npm run lint
→ eslint (whole project, eslint-config-next core-web-vitals + typescript), exit 0, no diagnostics

npm run build
→ next build: TypeScript compiled in 6.4s, 23 routes generated
  (/designer included), build completed successfully
```

Focused slice suites (all executed with `node --test`):

| Suite | Result |
|---|---|
| `tests/slice2-trigger-configuration.test.ts` (pre-existing partial work) | pass |
| `tests/trigger-form-validation.test.ts` (new: field-level validation contracts, backend validation parity, form semantics + link guards) | 7/7 pass |
| `tests/slice2-trigger-integration.test.ts` (new: load-on-selection, selection reconciliation, secret lifetime, delete path, manual copy, pinned-version default, dirty-mode switch) | 8/8 pass |
| `tests/forms.test.ts`, `tests/step62-hitl-webhooks.test.ts` (regression for the shared helpers) | pass |

**Test-style honesty:** this frontend has no DOM/component test runner (`package.json` has no React Testing Library; `npm test` runs `node --test tests/*.test.ts`). Pure logic is asserted behaviourally (validation helpers, `reconcileTriggerSelection`, summary helpers); the panel's React wiring is asserted through **source-contract tests** over `TriggerConfigurationPanel.tsx`/`WorkflowDesigner.tsx` plus typecheck, lint and a full `next build`. No browser-based E2E was run (no browser harness, no gateway container in this environment).

### 6.4 Runtime (live local stack) — see §7

### 6.5 Independent read-only review

A code-reviewer agent (`nvidia/mistralai/mistral-large-4-1t-a52b#high`) reviewed the final diff against the architecture constraints; the outcome and every accepted finding are recorded in §7.1.

---

## 7. Runtime evidence (live, real services)

Executed **inside the already-running `orynx-orchestrator-service-1` container** against the live orchestrator (`http://localhost:8082`), using a real auth-service registration/login (user id 42). No container was started, stopped or reconfigured; only records created by the E2E script were touched.

| Step | Request | Observed |
|---|---|---|
| Health | `GET /api/v1/platform/health` | `200 {"gateway":"UP","orchestrator":"UP","planning":"UP"}` |
| Create workflow | `POST /api/v1/workflows` | `200` → id 47, `currentVersion: 1`, `userId: 42` |
| Manual run | `POST /api/v1/workflows/47/executions {"versionNumber":1}` | `200` → execution **#40**, `versionId 47`, `versionNumber 1`, later `COMPLETED` |
| Public form submit | `POST /api/v1/forms/submit/slice2-runtime-20261211162111` (no auth, `Idempotency-Key: slice2-runtime-sub-1`) | `202 {"status":"DISPATCHED","executionId":41,"duplicate":false}` → execution **#41** `COMPLETED`, `inputJson._trigger.source = FORM_SUBMISSION` |
| Form replay (same key) | same request | `200 {"status":"DUPLICATE","executionId":41,"duplicate":true}` — **one** execution, no second dispatch |
| Durable schedule create | `POST /api/v1/schedules` (`0 * * * * *`, `enabled: true`, `CURRENT_VERSION_AT_FIRE_TIME`) | `201` → schedule id 3, `nextFireAt` set, `versionPolicy CURRENT_VERSION_AT_FIRE_TIME` |
| Real scheduler dispatch | (waited for the running `DurableSchedulePoller`) | `schedule_executions` row: `executionId 42`, `resolvedVersionId 47`, `resolvedVersionNumber 1`, `dispatchStatus DISPATCHED`, `schedulerLatenessMs 1305`, `scheduleGeneration 1` → workflow execution **#42** `COMPLETED` |
| Webhook registration | `POST /api/v1/webhooks/triggers` | `500 {"error":"Secrets vault is not configured: ORYNX_SECRETS_MASTER_KEY must be a valid 256-bit key"}` — **fail-closed** because the running container has `ORYNX_SECRETS_MASTER_KEY=` (empty). The webhook path is proven instead by the PostgreSQL suites (`WebhookTriggersPostgreSqlTest`: registration, HMAC ingest, duplicate delivery, current-version dispatch, disable → 409). |
| Unified facade on the running container | `GET /api/v1/workflows/47/triggers` | `404` — the running image predates this slice's facade endpoint (the container was built before the working-tree changes). The new endpoint is verified by the containerized PostgreSQL suite, not by that pre-built image. |
| Cleanup | `POST /api/v1/schedules/{2,3}/disable`, `POST /api/v1/forms/triggers/3/disable` | `200` — all recurring runtime activity stopped; workflow #47 and its execution history remain as evidence. |

**Not claimed:** no gateway container was running in this environment (the gateway service is not part of the running compose set), so the browser→gateway hop was not exercised live; gateway routing/security for the new path is unchanged and covered by the gateway's own route/JWT/rate-limit suites plus the orchestrator-side 401/404 behaviour above.

---

## 7.1 Independent review outcome

A read-only code-reviewer agent (`nvidia/mistralai/mistral-large-4-1t-a52b#high`, session `ses_d99deac42ffegbGSqbK3vxLxC0`) audited the final diff against the architecture constraints and verified the UI claims against the authoritative backend code (`WebhookSecurityValidator`, `FormSchemaValidator`, `CronScheduleCalculator`, `DurableScheduleService`, `WebhookService`, `FormTriggerService`, the three controllers, `WorkflowService`, migrations V6/V7/V10/V17, `UserContextFilter`, gateway route table).

**Verdict: no blockers, no major defects.** The reviewer confirmed that the facade is read-only, tenant-scoped (owner check before trigger queries + per-store owner-scoped reads → 404 cross-owner), bounded (page ≥ 0, size 1–100, fixed `id DESC`), leaks no secrets (`signingSecret` is always null on reads, `encryptedSecret` is never mapped), and that the UI copy matches the real backend behaviour (create-with-`enabled=true`, webhook/form delete cascades via V10/V17, schedule executions retained via V7 `SET NULL`, webhook/form dispatch resolving the current version at delivery).

| # | Finding (severity) | Disposition |
|---|---|---|
| 1 | `frontend/src/lib/webhooks/helpers.ts` — the client checked secret *length* only, while `WebhookSecurityValidator.validateProvidedSecret` also rejects characters `<= 0x20` and `0x7F` (minor) | **Fixed** — the client now rejects whitespace/control characters with the same rule and a matching message; covered by a new test |
| 2 | `frontend/src/lib/designer/triggerConfiguration.ts` — the client capped the *raw* cron length at 128, but the server normalizes a 5-field expression by prepending `"0 "` and caps the *normalized* length (minor) | **Fixed** — the client now mirrors `CronScheduleCalculator.normalizeAndValidateCron` (whitespace collapse + normalized length); covered by a new test (126-char 5-field accepted, 128-char rejected) |
| 3 | `frontend/src/components/designer/WorkflowDesigner.tsx` — clicking a different trigger type in the strip while a draft was dirty silently kept the previous mode (minor) | **Fixed** — the strip now opens the panel and reports “Designer action blocked: Unsaved trigger changes…” instead of silently ignoring the request; the panel's own mode chips keep the discard-confirmation flow |
| 4 | `frontend/src/lib/designer/triggerConfiguration.ts` — `activeCount` counts the legacy one-shot schedule as active (minor) | **Dismissed with evidence** — the facade exposes `workflows.scheduled`, which the legacy `WorkflowScheduler` clears atomically when it claims the row (`UPDATE … SET scheduled = false WHERE id = ? AND scheduled = true`). `scheduled = true` therefore means the one-shot is still pending, i.e. genuinely active; a fired one-shot reports `scheduled = false` and is not counted |

Reviewer false alarms that were checked and accepted as non-defects: the one-time secret surviving a manual refresh (intentional — it is cleared on mode change, record switch, new draft, delete and close, and the backend never returns it again); a mid-flight mode change reconciling with a stale closure (state is per-mode and the mode effect re-applies); the transient empty `<select>` value between a delete and `creatingNew = true` (unreachable in practice); the facade accepting arbitrarily large `page` values (empty result, no resource issue); no gateway change needed (`/api/v1/workflows/**` already routes to the orchestrator).

---

## 8. Limitations and known gaps

1. **The running compose stack predates this slice.** The new facade endpoint returns 404 there until the orchestrator image is rebuilt/redeployed; rebuilding images was intentionally not done (no infrastructure actions).
2. **Webhook registration cannot be exercised in that running container** because `ORYNX_SECRETS_MASTER_KEY` is empty — a deliberate fail-closed behaviour of `AesGcmSecretCipher`. Set a valid 256-bit base64 key to enable webhook registration in that environment.
3. **The gateway service was not running** in this environment, so no live browser-level E2E through the gateway was performed; the frontend is verified by unit/structural tests, typecheck and lint instead.
4. **Saved webhook/form definitions are not editable** — the authoritative services expose no update contract for them (and no secret-rotation contract). The Designer offers create + enable/disable (+ delete) and points to the existing management screens; inventing update/rotation semantics was out of scope.
5. **Legacy one-shot scheduling** (`workflows.scheduled`) stays metadata-only in the facade; it is not migrated or converted into a durable recurring schedule.
6. **`CURRENT_VERSION_AT_FIRE_TIME` resolves the version when the dispatch transaction starts** (TX3), which can be slightly after the nominal cron instant — i.e. "current when scheduled dispatch starts". Capturing the version at the nominal slot would be a separate scheduling-policy change and was not made here.
7. **Facade pagination is a single bounded page per collection** (`size` ≤ 100). The frontend surfaces a "partially loaded" summary when a collection exceeds it; per-collection pagination was not exposed because the response shape was kept stable.
8. **Existing trigger audit history is not rendered in the Designer** beyond the latest delivery/submission row; the full history stays in the existing management screens and their existing endpoints.
9. **Post-HEAD test overlap**: the pre-existing partial work placed a facade aggregation test inside `WebhookTriggersPostgreSqlTest`; the new dedicated `WorkflowTriggerFacadePostgreSqlTest` covers the same ground more completely. The overlapping pre-existing test was left untouched (it is user work and is not incorrect).

---

## 9. Files

### 9.1 New (added by this slice)

| File | Purpose |
|---|---|
| `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadeController.java` | read-only aggregation endpoint |
| `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadeService.java` | ownership-scoped aggregation service |
| `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/trigger/dto/WorkflowTriggersResponse.java` | response DTO (3 pages + legacy metadata + current version) |
| `services/orchestrator-service/src/test/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadeControllerTest.java` | controller unit tests (page bounds, ordering) |
| `services/orchestrator-service/src/test/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadeServiceTest.java` | service unit tests (auth, ownership, aggregation) |
| `services/orchestrator-service/src/test/java/com/orynx/orchestrator/workflow/trigger/WorkflowTriggerFacadePostgreSqlTest.java` | **new in this session** — 4 real-PostgreSQL vertical-slice tests |
| `frontend/src/components/designer/TriggerConfigurationPanel.tsx` | Designer trigger drawer |
| `frontend/src/lib/designer/triggerConfiguration.ts` | schedule draft model, validation, summary helpers |
| `frontend/src/types/trigger.ts` | facade response/summary types |
| `frontend/tests/slice2-trigger-configuration.test.ts` | frontend slice tests |
| `frontend/tests/trigger-form-validation.test.ts` | field-level validation + form/navigation contract tests |
| `frontend/tests/slice2-trigger-integration.test.ts` | **new in this session** — load-on-selection, selection reconciliation, secret lifetime, delete path, manual copy, pinned-version default |
| `SLICE2_UNIFIED_TRIGGER_CONFIGURATION_REPORT.md` | this report |

### 9.2 Modified (pre-existing working-tree changes, reviewed + completed in this session)

`frontend/src/components/designer/WorkflowDesigner.tsx`, `frontend/src/lib/forms/helpers.ts`, `frontend/src/lib/webhooks/helpers.ts`, `frontend/src/services/api.ts`, `frontend/tests/forms.test.ts`, `services/gateway-service/.../GatewayRateLimitService.java`, `services/orchestrator-service/.../form/FormTriggerRepository.java`, `.../form/FormTriggerService.java`, `.../schedule/DurableScheduleService.java`, `.../schedule/WorkflowScheduleRepository.java`, `.../webhook/WebhookService.java`, `.../webhook/WebhookTriggerRepository.java`, `.../form/FormTriggerPostgreSqlTest.java`, `.../webhook/WebhookTriggersPostgreSqlTest.java`.

### 9.3 Untouched (verified, deliberately)

Execution service, gateway route table, Flyway migrations, the `workflow_triggers`-style speculative model (never created), the existing schedules/webhooks/forms management pages, and all pre-existing investigation/completion reports.

---

## 10. Agent and model evidence

| Role | Agent | Session ID | Configured model | Actual runtime model / provider / reasoning | Task | Result |
|---|---|---|---|---|---|---|
| Architect | `architect` | `ses_d9a27075affevKtclRQy7SXoA1` | `nvidia/moonshotai/kimi-k3.1-pro#high` | **Not exposed by the harness** — no independent runtime identity/provider/reasoning telemetry is available to this session | read-only architecture mapping + gap review | completed; its findings (summary not preloaded, selection not reconciled, secret lifetime, no delete path, webhook validation parity, manual copy) were adopted and implemented |
| Senior Coder (frontend) | `senior-coder` | `ses_d9a1f6f92ffeOH34Tkm6g72Te3` | `nvidia-second/moonshotai/kimi-k3.1-pro` | **Not exposed by the harness** | frontend dirty-navigation guard, form semantics, field-level accessible validation, frontend tests | completed; its own evidence: `node --test tests/trigger-form-validation.test.ts tests/slice2-trigger-configuration.test.ts tests/forms.test.ts tests/step62-hitl-webhooks.test.ts` 25/25, `npm test` 172/172, typecheck pass, lint pass |
| Code Reviewer | `code-reviewer` | `ses_d99deac42ffegbGSqbK3vxLxC0` | `nvidia/mistralai/mistral-large-4-1t-a52b#high` | **Not exposed by the harness** | read-only review of the final diff against the architecture constraints | *(result recorded in §7.1)* |
| Lead (this session) | main agent | — | `nvidia/minimaxai/minimax-m3.1-flash` (session model, NVIDIA) | session model/provider is `nvidia/minimaxai/minimax-m3.1-flash`; reasoning variant not exposed | backend facade review + new PostgreSQL tests, live runtime E2E, integration, report | completed |

- Concurrency never exceeded **2** subagents (architect + senior coder in phase 1; code reviewer alone in phase 2).
- `opencode models` was checked before use and lists the pinned NVIDIA IDs (`nvidia/moonshotai/kimi-k3.1-pro`, `nvidia-second/moonshotai/kimi-k3.1-pro`, `nvidia-second/nvidia/nemotron-3.5-lightning-30b-a3b`, `nvidia/mistralai/mistral-large-4-1t-a52b`); the `#high` / `#none` reasoning variants are not listed by the CLI. No provider was switched and no rate-limit fallback was used.
- The repository `AGENTS.md` was updated mid-session to list `opencode/...-free` ids for some roles; those are **not** NVIDIA, and the same file mandates "Use NVIDIA Build only" while the task also requires NVIDIA-only models, so only NVIDIA-pinned ids were used.

---

## 11. Safety confirmation

- **Git**: no `commit`, `push`, `fetch`, `pull`, `rebase`, `branch switch`, `stash`, or destructive git operation was executed. Branch `main`, HEAD `3a0adaf8e254a9d18839d86373b6721cdb1782ee`, `main...origin/main [ahead 4, behind 0]` — identical to the pre-work baseline.
- **Working tree**: every pre-existing modified and untracked file listed in the baseline was preserved; no pre-existing file was deleted, overwritten or reverted. The only backend file authored in this session is the new `WorkflowTriggerFacadePostgreSqlTest.java`.
- **Database**: no migration was applied to any shared database, no schema was altered, no data was deleted. PostgreSQL-backed tests used disposable Testcontainers (`postgres:17`) only.
- **Infrastructure**: no container was created, started, stopped, restarted or reconfigured; no compose file, gateway route, rate-limit or environment variable was changed. The live E2E used the existing running containers read/write-ly against records it created itself, then disabled the recurring schedule and the form trigger.
- **Dependencies**: no new runtime or build dependency was added to any module.
