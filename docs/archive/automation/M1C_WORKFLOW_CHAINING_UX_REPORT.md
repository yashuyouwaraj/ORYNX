# M1-C — Workflow chaining UX (Designer config + execution history + navigation)

**Date:** 2026-12-14  
**Scope:** M1-C closure only (no M1-D/connector work). Existing implementation preserved; no redesign.

## Safety / constraints honored
- Preserved all existing working-tree changes; no staging/commit/push/fetch/pull/rebase/reset/clean/stash/branch switch.
- Did not open/print/copy/stage/modify `FORM_TRIGGER_INVESTIGATION_REPORT.md`.
- No deploy, no shared-infrastructure restart, no DB volume reset.
- No migration added (no real schema gap demonstrated).

## Final decision
**M1-C COMPLETE (acceptance criteria verified).**

Residual non-blocking limitations are recorded below (no blocking defect / no missing required evidence for the stated M1-C acceptance criteria).

## API contract (inspected)
- Endpoint: `GET /api/v1/workflows/{id}/executions/{executionId}/children` (`WorkflowController#getChildExecutions`) under `/api/v1/workflows`.
- Response: `List<WorkflowExecutionResponse>` (no pagination exposed; no speculative pagination test added).
- Ownership/isolation: service resolves workflow via `getWorkflow(workflowId,userId)` (`findByIdAndUserId`) and execution via `findByIdAndWorkflowId(executionId,workflowId)`; missing/inaccessible => `WorkflowNotFoundException` (mapped 404, no existence leak). Children query is additionally user-scoped (`findByParentExecutionIdAndWorkflow_UserIdOrderByStartedAtDescIdDesc`).
- Ordering: deterministic `startedAt desc, id desc`.
- Response fields verified: `workflowId`, `parentWorkflowId`, `parentExecutionId`, `triggerSource`, `chainDepth` (plus execution identity/status/timestamps).

## Code changes made during this closure (minimal, M1-C scoped)
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/execution/WorkflowExecutionRepository.java`
  - Added join-fetch for children query (`findByParentExecutionIdAndWorkflow_UserIdOrderByStartedAtDescIdDesc`) to avoid N+1 workflow access.
  - Added `findAllByIdWithWorkflow` (join-fetch) for batched parent workflow-id mapping.
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/WorkflowService.java`
  - `buildParentWorkflowIdMap` uses batched join-fetch query (no per-row lazy workflow lookup).
  - Removed redundant dead `findById` in `toExecutionResponse(WorkflowExecution)`.
  - Fixed HIGH/MEDIUM review finding: compute resolved `autoTriggerOnDependency` once and persist it to both the new version snapshot and workflow entity during update (previously version snapshot captured pre-update value).
- `frontend/src/lib/designer/store.ts`
  - Fixed HIGH review finding: when `dependsOnWorkflowId` is set, always send explicit `autoTriggerOnDependency` boolean (`true`/`false`) so disabling auto-trigger persists (previously false was omitted and backend kept old value).
- `frontend/src/components/workflow-detail/ExecutionHistoryPanel.tsx`
  - Fixed MEDIUM review finding: duration column uses `formatDurationMs(exec.startedAt, exec.completedAt)` (previously passed `durationMs` to a `(startedAt, completedAt)` signature, rendering "-").
- `frontend/src/components/workflow-detail/WorkflowDetailView.tsx`
  - Fixed LOW review finding: selected execution lookup falls back to `childExecutions` when the selected child is not on the current history page.
- Tests added/extended (see below).

## Exact test files and API cases

### Added/extended backend tests
1. `services/orchestrator-service/src/test/java/com/orynx/orchestrator/chain/WorkflowExecutionChildrenPostgreSqlTest.java` (real PostgreSQL/Testcontainers, Flyway validate)
   - `childrenEndpoint_returnsCorrectChildren_withExpectedFields` — correct children returned for requested parent; fields include `workflowId,parentWorkflowId,parentExecutionId,triggerSource,chainDepth`.
   - `childrenEndpoint_ordersDeterministically_andSupportsCrossWorkflowParentChildRelationship` — deterministic ordering (`startedAt desc, id desc`) across 2 children from different child workflows sharing one parent execution; cross-workflow relationship and field mapping asserted.
   - `childrenEndpoint_returnsEmptyList_whenParentHasNoChildren` — parent with no children.
   - `childrenEndpoint_deniesMissingOrInaccessibleParentOrWorkflow` — missing workflow, missing execution under workflow, execution belongs to different workflow, inaccessible other-user workflow (ownership isolation / no leak via 404 path).
   - `executionDetailAndHistory_includeParentWorkflowIdMapping` — execution detail and non-paged history include `workflowId/parentWorkflowId/parentExecutionId/triggerSource`.
   - `pagedExecutionHistory_andDetail_includeAllChainFields` — paged history (`getWorkflowExecutionHistory` pageable path used by UI) and detail include `workflowId,parentExecutionId,parentWorkflowId,triggerSource,chainDepth` (added during independent verification).
2. `services/orchestrator-service/src/test/java/com/orynx/orchestrator/workflow/WorkflowChildrenControllerSecurityTest.java` (MockMvc + `UserContextFilter` + `GlobalExceptionHandler`)
   - `childrenEndpoint_rejectsAnonymousRequest` — 401 no token.
   - `childrenEndpoint_rejectsInvalidToken` — 401 invalid token.
   - `childrenEndpoint_returnsOwnerScopedChildrenWithChainFields` — 200 owner-scoped response contract fields.
   - `childrenEndpoint_returnsNotFoundForMissingOrInaccessibleParent` — 404 missing/inaccessible.

### API cases covered (mapped)
- Authentication/ownership HTTP behavior: covered (401/404/200). 
- Correct children for requested parent: covered.
- Deterministic ordering: covered.
- Cross-workflow parent-child relationship: covered.
- `workflowId` and `parentWorkflowId` response fields: covered (children + detail + history + paged history).
- Parent execution with no children: covered.
- Missing and inaccessible parent/workflow behavior: covered.
- Pagination: **not exposed by endpoint** (endpoint returns list) — no speculative pagination test added.
- Execution detail and history mappings for `parentWorkflowId`: covered.

## Backend regression commands and results (exact)

Working dir: `services/orchestrator-service` (sequential runs; no overlapping Maven runs against shared test infra).

| Command | Result |
|---|---|
| `.\mvnw.cmd -q -DskipTests test-compile` | PASS (exit 0) |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowChildrenControllerSecurityTest" test` | BUILD SUCCESS — Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowExecutionChildrenPostgreSqlTest" test` | BUILD SUCCESS — Tests run: 6, Failures: 0, Errors: 0, Skipped: 0 (transient poller connection-closed stack trace during Testcontainers shutdown; surefire summary clean) |
| `.\mvnw.cmd -q -DskipTests test-compile` (after N+1 fix) | PASS (exit 0) |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowChildrenControllerSecurityTest,WorkflowExecutionChildrenPostgreSqlTest" test` | BUILD SUCCESS — Tests run: 10, Failures: 0, Errors: 0, Skipped: 0 |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowChainUnitTest,ExecutionIdempotencyKeyValidatorTest,WorkflowServiceIdempotencyUnitTest,OrchestratorKafkaKeyAndIdempotencyTest,WebhookSecurityValidatorTest,FormSchemaValidatorTest,WorkflowSchedulerTest,WorkflowLifecycleTransitionTest,WorkflowTriggerFacadeServiceTest,WorkflowTriggerFacadeControllerTest,WorkflowChildrenControllerSecurityTest" test` | BUILD SUCCESS — Tests run: 79, Failures: 0, Errors: 0, Skipped: 0 |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowChainingPostgreSqlTest,WorkflowExecutionIdempotencyPostgreSqlTest,TriggerProvenancePostgreSqlTest" test` | BUILD SUCCESS — Tests run: 18, Failures: 0, Errors: 0, Skipped: 0 |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowSchedulerPostgreSqlTest,ScheduleOrphanRecoveryPostgreSqlTest,WebhookTriggersPostgreSqlTest,WebhookDispatchDurabilityPostgreSqlTest,WebhookTriggerUpdatePostgreSqlTest,WebhookTriggerTestPostgreSqlTest" test` | BUILD SUCCESS — Tests run: 57, Failures: 0, Errors: 0, Skipped: 0 (shutdown-time Testcontainers/Hikari/Kafka noise after tests; surefire summary clean) |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=FormTriggerPostgreSqlTest,FormTriggerTestPostgreSqlTest,WorkflowTriggerFacadePostgreSqlTest,M0MigrationPostgreSqlTest,M0SchemaVerifierPostgreSqlTest,WorkflowLifecyclePostgreSqlTest,WorkflowExecutionChildrenPostgreSqlTest" test` | BUILD SUCCESS — Tests run: 36, Failures: 0, Errors: 0, Skipped: 0 (shutdown-time container-connection noise after tests; surefire summary clean) |
| `.\mvnw.cmd "-Dsurefire.useFile=false" "-Dtest=WorkflowChainingPostgreSqlTest,WorkflowChainUnitTest,WorkflowExecutionChildrenPostgreSqlTest,Step56WorkflowVersioningPostgreSqlTest" test` (after review fixes) | BUILD SUCCESS — Tests run: 21, Failures: 0, Errors: 0, Skipped: 0 |

**Regression areas covered by the above (as requested):** workflow chaining and chain dispatcher; chain depth/cycle protections; execution idempotency; trigger provenance; schedule dispatch and recovery; webhook durability/retry/lease recovery/secret rotation/update; form dispatch and safe trigger test events; workflow trigger facade; M0 migration and schema verifier; M1-A lifecycle; M1-B safe test events (webhook/form trigger test suites); all M1-C history/navigation backend tests.

**Note on shutdown noise:** some PG/Testcontainers runs emitted post-test Hikari "connection refused" / Kafka producer-closed warnings during Spring context teardown after surefire reported results; Maven surefire summaries were clean (0 failures/errors/skips) and builds exited SUCCESS.

## Frontend test/typecheck/lint/build results (exact)

Working dir: `frontend`.

| Command | Result |
|---|---|
| `npm run lint` | EXIT 0 — 0 errors, 2 warnings (pre-existing, unrelated to M1-C; see policy note) |
| `npm test` | PASS — 195 tests, 195 pass, 0 fail, 0 skipped |
| `npx tsc --noEmit` | EXIT 0 (PASS) |
| `npm run build` | PASS — Next.js 16.4.6 production build compiled successfully (`next build`, Turbopack) |

### Pre-existing lint warnings (accepted by repo policy)
- File: `frontend/tests/slice3-trigger-lifecycle.test.ts` (not modified by M1-C)
  - line 50: `@typescript-eslint/no-unused-vars` — `'section' is defined but never used` (warning)
  - line 88: `@typescript-eslint/no-unused-vars` — `'res' is assigned a value but never used` (warning)
- Policy evidence: `frontend/package.json` script is `"lint": "eslint"` (no `--max-warnings=0`); `.github/workflows/ci.yml` runs `npm run lint` (line 247). Lint exits 0 with warnings; warnings are therefore acceptable under current CI/lint policy. No M1-C-introduced lint errors/warnings remained.

## Independent reviews (actual)

- `@tester` (subagent, session `ses_d8a4eb163ffeDp8h4RL4fpKkv1`, completed, read-only verification): verified PG+HTTP children contract, ownership isolation/no-leak 404, parent/child correctness, deterministic ordering, cross-workflow relationship, execution detail/history/paged-history mappings, N+1 join-fetch path, and regression artifact counts. Confirmed Docker 29.8.1 available. Reran `WorkflowExecutionChildrenPostgreSqlTest` after adding missing paged-history mapping assertion: **7 tests, 0 failures/errors/skips, exit 0**. Verdict: acceptance not blocked. Residual notes (non-blocking): no frontend component tests for M1-C UI (repo has no React component test harness; node:test only), unbounded children list by contract design (no pagination exposed), theoretical NULL-`startedAt` ordering nuance (startedAt is set at creation).
- `@code-reviewer` (subagent, session `ses_d8a4eb162ffeVH2geD6eEOQE4i`, completed, read-only): no CRITICAL findings. Findings and resolution:
  - **HIGH H1 (fixed):** Designer omitted `autoTriggerOnDependency` when false, so disabling auto-trigger was not persisted by backend update (kept old value). Fixed by sending explicit boolean in `frontend/src/lib/designer/store.ts` when `dependsOnWorkflowId` is set; reran affected frontend checks.
  - **MEDIUM M1 (fixed):** `WorkflowService.updateWorkflow` persisted new version snapshot before applying resolved `autoTriggerOnDependency`, storing stale value in version definition. Fixed by computing resolved flag once and using it for both version snapshot and entity (`WorkflowService.java`); reran affected backend tests.
  - **MEDIUM M2 (fixed):** Execution history duration rendered `-` because `formatDurationMs(startedAt, completedAt)` was called with `durationMs` only. Fixed in `ExecutionHistoryPanel.tsx`; reran frontend checks.
  - **LOW L1 (fixed, safe):** selecting a child execution not on current history page could null out detail panel. Fixed with childExecutions fallback in `WorkflowDetailView.tsx`.
  - No defects found by reviewer in: authorization/tenant isolation, N+1/query shape (after join-fetch fix), parent identity mapping, API contract compatibility, version-resolution/dispatch semantics, duplicate orchestration/history state.

## Remaining limitations (non-blocking)
- No dedicated frontend component tests for M1-C chain config / children list / parent-child navigation states (repo uses `node --test` for TS tests; no React component harness). Behavior covered indirectly by typecheck, lint, existing 195 frontend tests, build, and code review.
- Children endpoint is intentionally unpaginated (returns `List<WorkflowExecutionResponse>`) per current contract; acceptable for expected chain volumes.
- Theoretical NULL-`startedAt` ordering nuance noted by tester is not reachable in normal creation paths (startedAt set at creation).
- Review-noted residual risk (pre-existing semantics, not M1-C regression): `buildParentWorkflowIdMap` has no tenant filter but is safe given cross-owner chaining is rejected at enqueue; legacy/manual bad data could leak parent workflow ID only in that inconsistent case.

## Final git status
```
 M docs/API_ENDPOINTS.md
 D frontend/AGENTS.md
 D frontend/CLAUDE.md
 M frontend/src/components/designer/WorkflowDesigner.tsx
 M frontend/src/components/workflow-detail/ExecutionHistoryPanel.tsx
 M frontend/src/components/workflow-detail/WorkflowDetailView.tsx
 M frontend/src/lib/designer/serialization.ts
 M frontend/src/lib/designer/store.ts
 M frontend/src/lib/designer/types.ts
 M frontend/src/services/api.ts
 M frontend/src/types/workflow.ts
 M services/orchestrator-service/src/main/java/com/orynx/orchestrator/execution/WorkflowExecutionRepository.java
 M services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/WorkflowController.java
 M services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/WorkflowService.java
 M services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/execution/dto/WorkflowExecutionResponse.java
 M services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/version/WorkflowVersionDefinition.java
?? docs/M1C_WORKFLOW_CHAINING_UX_REPORT.md
?? frontend/src/components/designer/ChainConfigurationPanel.tsx
?? services/orchestrator-service/src/test/java/com/orynx/orchestrator/chain/WorkflowExecutionChildrenPostgreSqlTest.java
?? services/orchestrator-service/src/test/java/com/orynx/orchestrator/workflow/WorkflowChildrenControllerSecurityTest.java
```

## Configured vs actual model identities
- **Configured (pinned policy, AGENTS.md):** Architect `opencode/deepseek-v4.1-flash-free`; Senior Coder `nvidia-second/nvidia/nemotron-3-ultra-550b-a55b`; Fast Coder `opencode/nemotron-3.5-lightning-free`; Tester `opencode/mimo-v2.6-flash-free`; Code Reviewer `nvidia/mistralai/mistral-large-4-1t-a52b` (NVIDIA Build only; IDs unvalidated against live catalog in this run).
- **Actual runtime model/provider identities:** **UNVERIFIED** (no authoritative telemetry exposed by harness). Subagent child session IDs recorded for audit: tester `ses_d8a4eb163ffeDp8h4RL4fpKkv1`, code-reviewer `ses_d8a4eb162ffeVH2geD6eEOQE4i`.
