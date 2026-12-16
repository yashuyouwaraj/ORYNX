# M1 — Phase 1 Trigger Framework Completion Report

**Baseline:** `main` @ `98fe199` (M0 committed as "fix(orchestrator): harden trigger dispatch durability"), clean tree at start.
**Implemented slice:** **M1-A — Trigger configuration lifecycle: in-place webhook/form update + webhook secret rotation.**
**Status:** implemented, independently tested, reviewed; no HIGH/MEDIUM findings remain.
**Migration:** none. V18 remains the latest Flyway migration. No gateway/execution-service change.

---

## 1. Verified baseline and gap matrix

Post-M0 audit by `@architect` (read-only; evidence from live code+tests, pre-M0 audit treated as hypotheses). Note: the roadmap file under `C:\Users\AMANY\Downloads\...` was outside the agent sandbox, so Phase-1 scope was derived from `docs/PHASE1_AUTOMATION_INTEGRATION_AUDIT.md` §9 plus code evidence; this affects at most slice ranking, not the gap evidence.

| # | Candidate gap | Classification | Evidence (summary) |
|---|---|---|---|
| 1 | Workflow-to-workflow (chain) invocation | **Backend COMPLETE / designer UX PARTIAL** | Config `dependsOnWorkflowId`/`autoTriggerOnDependency` owner-scoped with cycle guard; durable dispatch, provenance `WORKFLOW_CHAIN`, idempotency key + unique constraint, depth limit 5 (enqueue+dispatch+DB check), cross-owner `SKIPPED`; 6 PG tests incl. crash-recovery/no-duplicate. Frontend: `dependsOnWorkflowId` only in TS types, never set by UI; trigger panel has no chain mode; no chain-dispatch history endpoint. → deferred M1-C. |
| 2 | Manual execution Idempotency-Key in UI | **Backend COMPLETE / frontend MISSING** | Backend accepts/validates header, replay returns existing row (5 PG tests). Frontend `startWorkflowExecution` (`api.ts:585`) sends no header; double-click ⇒ duplicate. → deferred M1-D (micro-slice). |
| 3 | Schedule/webhook/form management | **PARTIAL (fixed by M1-A)** | Schedules: full CRUD+pause/resume. Webhooks/forms: no update, no secret rotation; UI "edit" was delete+recreate, losing identity/history (deliveries cascade on delete). All needed columns already exist (V10/V17) ⇒ no migration. **→ implemented in M1-A.** |
| 4 | Test-event handling | **MISSING → deferred M1-B** | No test/ping/simulate endpoint; nothing distinguishes simulation from real execution. Needs simulation-semantics design so dry-runs don't pollute execution/delivery history. |
| 5 | Trigger delivery history | **COMPLETE webhook/form/schedule; chain endpoint missing** | Webhook deliveries (status, executionId, failureReason, attempts, nextAttemptAt, dispatchedAt), form submissions, schedule executions all owner-checked+paginated. Minor asymmetries: schedule response lacks attempt fields, form lacks maxAttempts/nextAttemptAt; chain dispatches visible only via audit events. → deferred polish with M1-B/C. |
| 6 | HTTP request/response synchronous trigger | **NOT REQUIRED for Phase 1 (deferred, documented)** | Runtime is async by design (outbox→Kafka→leased DAG in execution-service); no completion-wait primitive exists in either service. A sync contract would need a new wait/notification channel + gateway long-poll semantics — new machinery contradicting the M0 durability model. Supported alternative today: `POST /workflows/{id}/executions` returns the execution record immediately; clients observe completion via execution history/events. Not claimed as sync support. |
| 7 | Workflow version semantics | **COMPLETE verified** | Schedule pinned (resolved at claim, audit-row failure if missing) vs current-at-fire; webhook/form dispatch current version (no version column, `versionNumber=null`); chain child latest; manual optional `versionNumber`. Covered by Step56/Step57/chain PG tests. |
| 8 | Docs/API accuracy post-V18 | **DRIFT (fixed for triggers by M1-A)** | `docs/API_ENDPOINTS.md` had no trigger/endpoints or Idempotency-Key docs; M1-A adds the Phase 1 trigger section. |

## 2. Architecture decisions

- **Slice choice:** M1-A over runner-ups (manual-run UI idempotency, chain designer UX, test events) because it is the only remaining gap that is security-relevant (a leaked webhook signing secret could previously only be rotated by delete-and-recreate, cascading away all delivery history including in-flight durable deliveries), impossible in the UI today, and requires zero schema change.
- **No polymorphic trigger table/registry, no new engine/scheduler, no gateway change** (routes are path-based; CORS already allows PUT). Existing authoritative per-type stores and owner-scoping patterns reused.
- **Immutable identity:** `triggerKey`/`formKey` and `workflowId` are rejected with 400 if present in update bodies (retargeting/renaming would silently break provider configuration and history continuity). `enabled` stays owned by enable/disable endpoints; unknown fields fail closed with 400 (`@JsonIgnoreProperties(ignoreUnknown=false)`, mapped to 400 by `GlobalExceptionHandler`).
- **Rotation semantics:** each call mints a new 256-bit secret (`SecureRandom` 32 bytes hex via existing `WebhookSecurityValidator.generateSecretHex()`), persisted only as ciphertext+IV+key-version in one transactional row update (no torn reads). Plaintext returned exactly once; old secret stops verifying immediately for new ingress; already-accepted deliveries are unaffected (signature verified at ingress only). Deliberately not idempotent; no dual-secret grace window (would need a column/migration — deferred until an operator requirement exists).
- **Partial-update semantics:** absent/`null` = unchanged; form `description: ""` explicitly clears. Updates are naturally idempotent; last-write-wins concurrency (no `@Version` today) accepted for owner-only config endpoints.
- **M0/V18 preserved:** no changes to ingest/submit/dispatch/claim code, no migration, verifier untouched.

## 3. Implemented scope (M1-A)

Backend (orchestrator-service only):

- `PUT /api/v1/webhooks/triggers/{id}` — update `name` (1–120), `eventType` (normalized), `replayWindowSeconds` (30–3600); at least one field required; immutable/unknown fields → 400; response `signingSecret=null`.
- `POST /api/v1/webhooks/triggers/{id}/rotate-secret` — rotates signing secret, returns new secret once.
- `PUT /api/v1/forms/triggers/{id}` — update `name` (1–120), `description` (≤500, `""` clears), `fields` (same `FormSchemaValidator` as create); at least one field required; immutable/unknown → 400.
- All paths: authenticated + owner-scoped (`findByIdAndUserId`), uniform 404 cross-owner, 401 unauthenticated, validation identical to create. Delivery/submission history and trigger identity (`id`, `triggerKey`/`formKey`) preserved; `updatedAt` advances.

Frontend:

- API client: `updateWebhookTrigger`, `rotateWebhookTriggerSecret`, `updateFormTrigger`; payload types added.
- Webhook view: Edit form (name/event type/replay window) and Rotate-secret action with confirmation warning ("previous secret stops working immediately"); new secret shown via the existing one-time banner and cleared from state on dismiss.
- Form view: Edit reusing the create field-editor; clearing description sends `""` explicitly.

Docs: trigger section added to `docs/API_ENDPOINTS.md` (all trigger endpoints, update/rotation semantics, `trigger_source` values, manual `Idempotency-Key`).

## 4. Deliberately deferred scope

| Item | Reason / destination |
|---|---|
| HTTP synchronous request/response trigger | Not required for Phase 1; async runtime by design (§1 row 6). Revisit only with a named product requirement and a design reusing execution events. |
| Test-event / simulation endpoints | Needs simulation semantics that must not pollute execution/delivery history (M1-B). |
| Chain designer UX + `WORKFLOW_CHAIN` display + chain-dispatch history endpoint | Backend complete; frontend-only slice (M1-C). |
| Manual-run `Idempotency-Key` in frontend + provenance surfacing | Backend complete; frontend micro-slice (M1-D). |
| Schedule/form history field asymmetries (`attemptCount` etc.) | Additive polish; bundle with M1-B/C history work. |
| Dual-secret grace window, `triggerKey` rename, `workflowId` retarget | Not required; explicit 400 is the safer Phase 1 contract. |
| Legacy `WorkflowScheduler` retirement | Deliberately retained (M0 §9): distinct supported one-shot feature. |
| Trigger-config versioning/snapshots | Phase 2 architectural item. |

## 5. Exact files changed

Modified:

- `docs/API_ENDPOINTS.md`
- `frontend/src/components/forms/FormTriggersView.tsx`
- `frontend/src/components/webhooks/WebhookTriggersView.tsx`
- `frontend/src/services/api.ts`
- `frontend/src/types/form.ts`, `frontend/src/types/webhook.ts`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/FormTriggerController.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/FormTriggerService.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/webhook/WebhookService.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/webhook/WebhookTriggerController.java`
- `services/orchestrator-service/src/test/java/com/orynx/orchestrator/form/FormTriggerPostgreSqlTest.java` (+1 update test method)

Created:

- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/webhook/dto/UpdateWebhookTriggerRequest.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/form/dto/UpdateFormTriggerRequest.java`
- `services/orchestrator-service/src/test/java/com/orynx/orchestrator/webhook/WebhookTriggerUpdatePostgreSqlTest.java` (14 tests)
- `frontend/tests/slice3-trigger-lifecycle.test.ts` (9–10 tests; suite total below)

## 6. API and migration changes

- Additive only: `PUT /api/v1/webhooks/triggers/{id}`, `POST /api/v1/webhooks/triggers/{id}/rotate-secret`, `PUT /api/v1/forms/triggers/{id}`. All existing endpoints/status codes/response shapes unchanged.
- Errors: cross-owner/missing → 404; unauthenticated → 401; invalid/empty/immutable/unknown-field update → 400.
- **No migration.** V18 remains latest; `OrchestratorSchemaInvariantVerifier` untouched.

## 7. Test commands and exact results

Independent verification by `@tester` (before LOW fixes), then Build reran affected subsets after fixes:

Backend (`services/orchestrator-service`):

```
.\mvnw.cmd -B test "-Dtest=WebhookTriggerUpdatePostgreSqlTest,WebhookTriggersPostgreSqlTest,WebhookDispatchDurabilityPostgreSqlTest,FormTriggerPostgreSqlTest,FormSchemaValidatorTest,WorkflowTriggerFacadePostgreSqlTest,TriggerProvenancePostgreSqlTest,M0MigrationPostgreSqlTest,M0SchemaVerifierPostgreSqlTest,Step57DurableSchedulingPostgreSqlTest,ScheduleOrphanRecoveryPostgreSqlTest,WorkflowExecutionIdempotencyPostgreSqlTest"
→ Tests run: 79, Failures: 0, Errors: 0, Skipped: 0 (BUILD SUCCESS)
```

Post-fix rerun (affected classes):

```
.\mvnw.cmd -B test "-Dtest=WebhookTriggerUpdatePostgreSqlTest,FormTriggerPostgreSqlTest,WebhookTriggersPostgreSqlTest"
→ Tests run: 23, Failures: 0, Errors: 0, Skipped: 0 (WebhookTriggerUpdate now 14 tests incl. immutable/unknown-field 400s and rotate-requires-auth)
```

Frontend (`frontend`):

```
node --test tests/slice3-trigger-lifecycle.test.ts tests/slice2-trigger-integration.test.ts tests/slice2-trigger-configuration.test.ts tests/forms.test.ts
→ 29 pass / 0 fail (both pre- and post-fix runs)
npx tsc --noEmit → exit 0
```

Coverage highlights asserted by tests: rotation old-secret→401 / new-secret→202+executionId; update preserves delivery rows and form submissions; cross-owner→404 (webhook+form); immutable `triggerKey`/`workflowId`/`signingSecret` and unknown `enabled`→400; rotate without token→401; pre-rotation ACCEPTED delivery still dispatches after rotation; update/GET responses never contain a secret. Two pre-existing Docker-teardown `SQLSTATE 08006` lines appeared in logs with zero test impact.

Limitations: frontend tests verify API wiring and UI element presence with stubbed fetch (no browser e2e against a live backend for this slice); full-repo suites were not rerun (out of changed scope; pre-existing unrelated failures exist in stale surefire reports from 2026-12-09).

## 8. Reviewer findings and resolutions

`@code-reviewer`: no CRITICAL/HIGH/MEDIUM. Three LOWs, all fixed:

1. Frontend couldn't clear form description (`undefined` dropped the key ⇒ confusing 400 when it was the only edit) → sends `""` explicitly when cleared.
2. Unknown PUT fields (e.g. `enabled`) silently ignored while declared immutables got 400 → `@JsonIgnoreProperties(ignoreUnknown=false)` on both update DTOs (400 via existing unreadable-body handler), covered by new test.
3. Null-vs-clear semantics undocumented → documented in `docs/API_ENDPOINTS.md` and DTO javadoc.

Residual (accepted, documented): concurrent rotations are last-write-wins (no `@Version`); the losing caller receives a secret that no longer verifies — owner-only endpoint, low impact. Torn reads disproven (single-row transactional triple update; per-request entity load).

Tester's caveats also addressed: immutable-field assertions extended beyond `triggerKey` (workflowId/signingSecret/unknown-field 400s) and rotate-requires-auth (401) added; frontend e2e remains a noted limitation.

## 9. Remaining risks

- Rotation immediately invalidates the old secret: a provider still signing with it gets 401s until reconfigured. Mitigated by explicit UI confirmation warning; no grace window (deferred, needs migration).
- Form field edits can invalidate an in-progress human submission (deterministic validator 400) — documented behavior, not a regression.
- Deferred Phase 1 gaps (§4) remain: chain designer UX/history, manual-run UI idempotency key, test events, schedule/form history field asymmetry, and the intentionally-absent HTTP sync trigger.
- Roadmap file under Downloads was inaccessible to the audit agent (sandbox); if it prioritizes differently, only slice sequencing changes — re-rank M1-B/C/D accordingly.

## 10. Git state and preserved changes

- Start: `main` @ `98fe199`, clean tree. End: M1-A changes uncommitted (11 modified files + 4 created, per §5), **nothing staged** (`git diff --cached` empty).
- Pre-existing unrelated files were untouched (none present at start; tree was clean). `FORM_TRIGGER_INVESTIGATION_REPORT.md` was never opened, copied, or staged.
- No commit/push/fetch/pull/rebase/reset/clean/stash/branch switch; no shared-infrastructure changes; no `.env`/model-config changes.

## 11. Configured vs actual model invocation report

| Agent | Configured model | Actual runtime model/provider | Reasoning effort | Session | Status | Work |
|---|---|---|---|---|---|---|
| `@architect` | `opencode/deepseek-v4.1-flash-free` | UNVERIFIED | UNVERIFIED | `ses_d90385fa8ffePQThTAhGOyfVTv` | completed | post-M0 gap audit + M1-A slice plan (read-only) |
| `@senior-coder` | `nvidia-second/nvidia/nemotron-3-ultra-550b-a55b` | UNVERIFIED | UNVERIFIED | `ses_d903466b9ffeDQ5FgsVAQLuAuG` | completed | M1-A backend+frontend+docs+tests (single writer) |
| `@tester` | `opencode/mimo-v2.6-flash-free` | UNVERIFIED | UNVERIFIED | `ses_d900c60a2ffeZOIJyOOkQ45rEu` | completed | independent rerun: 79 backend + 29 frontend pass; hygiene checks |
| `@code-reviewer` | `nvidia/mistralai/mistral-large-4-1t-a52b` | UNVERIFIED | UNVERIFIED | `ses_d900c457dffeNtJrsldVdyBft6` | completed in parallel with tester (2 concurrent max) | security/compat review; 3 LOWs, all fixed |

No provider fallback or model-configuration change occurred. Runtime telemetry is not exposed by this harness, so configured IDs are not claimed as proof of actual invocation.

## 12. Acceptance assessment

M1-A satisfies its acceptance criteria: in-place update/rotation preserving trigger identity and history; old secret rejected / new secret accepted with execution; form edits preserve submissions; owner-scoped 404/401 on all new paths; secrets never persisted client-side beyond one-time display or returned by GET/list/update; no migration; M0 suites green. The broader Phase 1 framework classification is recorded in §1 with deferred items (§4) explicitly scoped as M1-B/C/D — the synchronous HTTP trigger is intentionally not provided in Phase 1, with the supported alternative documented in §1 row 6.

**M1 (slice A) COMPLETE. Remaining Phase 1 gaps are deferred slices, not hidden: test events (M1-B), chain designer UX/history (M1-C), manual-run UI idempotency (M1-D).**
