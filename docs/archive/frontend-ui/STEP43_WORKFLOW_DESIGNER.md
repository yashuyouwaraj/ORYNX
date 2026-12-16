# Step 43 — Workflow Designer Overhaul: Professional Visual DAG Editor

## 1. Architecture & Graph Library Decision

### Graph Library: `@xyflow/react`
- **Why selected:** `@xyflow/react` (MIT license, actively maintained successor to `reactflow`) provides native React 19 & Next.js 16 compatibility, accessible handle-based edge connections, smooth pan/zoom, `fitView`, `MiniMap`, `Background`, and `Controls`, without reinventing a custom SVG/pan-zoom engine.
- **Dependency audit:** Installed with **0 npm audit vulnerabilities**.

### Design System Alignment (Step 42)
- Built inside `AppShell` (`/designer`) using Step 42 `orynxTokens`, customized MUI `Button`/`IconButton`/`Dialog`/`Drawer`/`Tooltip`, `StatusBadge`, and `ErrorState`.

---

## 2. Backend Contract Discovery & Supported Node Types

Inspected `orchestrator-service` (`WorkflowController.java`, `CreateWorkflowRequest.java`, `CreateWorkflowTaskRequest.java`, `DagValidator.java`) and `execution-service` (`TaskHandlerRegistry`, `DagConditionEvaluator`, `HttpCallTaskHandler`, `RetryBackoffCalculator`).

### Supported Task Types (`DagValidator.ALLOWED_TASK_TYPES`)
1. **`HTTP_CALL`** — External HTTP/REST invocation (`GET`, `POST`, `PUT`, `PATCH`, `DELETE`), target `url`, `headers` JSON (supports `{{secret:NAME}}` references), optional `body`.
2. **`TRANSFORM`** — Dataflow transformation using `{{tasks.<key>.output...}}` expressions.
3. **`ECHO`** — Structured payload pass-through/echo step.
4. **`SIMULATED`** — Simulated execution step for resilience/latency testing.
5. **`NOOP`** — Lightweight structural anchor, fan-in gate, or start/terminal milestone.

### Backend Model Constraints Reflected in the Designer
- **No separate `START`, `END`, `CONDITION`, or `DELAY` node types exist in `DagValidator.java`:**
  - Start nodes are **root tasks** (nodes with zero incoming `dependsOn` edges).
  - Conditional branching is represented via node-level **`when`** predicate JSON (`EQ`, `NEQ`, `GT`, `GTE`, `LT`, `LTE`, `CONTAINS`, `IN`, `EXISTS`, `NOT_EXISTS`) and **`joinPolicy`** (`ALL_SUCCESS` | `ANY_SUCCESS`).
- **Bounds:** `MAX_NODES = 100`, `MAX_EDGES = 500`, `MAX_DEPTH = 32`, `timeoutMs` (`100`–`300,000`), `maxRetries` (`0`–`10`), `taskKey` (`^[A-Za-z0-9._-]{1,64}$`).

---

## 3. Core Capabilities

### Graph Model & Undo/Redo (`src/lib/designer/store.ts`)
- Immutable snapshot history (`past` / `future`, capped at 50 entries) supporting deterministic `undo()` (`Ctrl+Z`) and `redo()` (`Ctrl+Shift+Z` / `Ctrl+Y`).
- Atomic node deletion removes all connected edges and clears selection.
- Connection creation (`addEdge`) rejects self-connections, duplicate edges, and cycles (`wouldCreateCycle`).

### Validation Engine (`src/lib/designer/validation.ts`)
- Deterministic validation (`validateDesignerDraft`) distinguishing `error`, `warning`, and `info` issues:
  - Missing workflow `name` / `goal`, empty DAG, node/edge/depth bounds.
  - Invalid/duplicate `taskKey`, blank task `name`, unsupported task type.
  - `HTTP_CALL` method/URL/headers JSON validation; `when` JSON validation; `timeoutMs` & `maxRetries` bounds.
  - Kahn's topological cycle detection, missing root node, and disconnected-node warnings.

### Draft Persistence (`POST /api/v1/workflows`)
- Because `WorkflowController` exposes `POST /api/v1/workflows` (`createWorkflow`) and has no `PUT`/`PATCH` draft-update endpoint, the designer operates in **explicit local draft mode** (`Local Draft · Unsaved`), never faking persistence.
- When authenticated with a Bearer JWT and structurally valid, **Create Workflow** serializes the graph into `CreateWorkflowRequest` (`toCreateWorkflowPayload()`) and submits it with W3C `traceparent` correlation.

---

## 4. Accessibility & Responsive Behavior
- **Keyboard:** Palette supports click-to-add; canvas supports `Ctrl/Cmd+Z`, `Ctrl/Cmd+Shift+Z`, `Delete`/`Backspace`, and `Escape` (guarded against active form inputs); `AppShell` adds `G then D` shortcut to jump to `/designer`.
- **Responsive:** Desktop renders a 3-pane workspace (Palette `236px` | React Flow Canvas | Inspector `330px`); `< lg` viewports adapt Palette and Inspector into MUI `Drawer`s toggled from the designer toolbar.

---

## 5. Verification, Prompt 2 Audit Remediations & Limitations

### Prompt 2 Audit Findings & Remediations
| ID | Severity | Finding | Remediation | Status |
| :--- | :---: | :--- | :--- | :---: |
| `S43-AUD-01` | **High** | Depth was 0-indexed in `validation.ts` vs 1-indexed in `DagValidator.java` (`MAX_DEPTH=32`), and `HTTP_CALL` URLs didn't reject embedded `user:pass@` credentials | Aligned depth calculation to 1-indexed (`depthMap = 1`) and added `new URL(...)` userInfo/host check in `validation.ts` | **Resolved** |
| `S43-AUD-02` | **High** | `validation.ts` did not validate `retryPolicy` (`initialBackoffMs`, `maxBackoffMs >= initialBackoffMs`, `backoffMultiplier`), and `NodeInspector` lacked `maxBackoffMs` and `jitter` inputs | Added full `retryPolicy` bounds & ordering validation in `validation.ts` and `Max Backoff (ms)` + `Jitter` controls in `NodeInspector.tsx` | **Resolved** |
| `S43-AUD-03` | **High** | `validation.ts` did not enforce `DagValidator`'s ban on `{{secret:...}}` in non-`HTTP_CALL` `config` and in `when` predicates | Added `SECRET_RESTRICTED_TO_HTTP_CALL` and `SECRET_FORBIDDEN_IN_WHEN` checks in `validation.ts` | **Resolved** |
| `S43-AUD-04` | **Medium** | Node drag-repositioning was not recorded in Undo/Redo history | Added `beginDragHistory()` in `store.ts` wired to `onNodeDragStart` in `WorkflowDesigner.tsx` | **Resolved** |
| `S43-AUD-05` | **Medium** | Rejected cycle/validation error banner had no explicit dismiss button | Added `Dismiss` button on `feedbackError` banner in `WorkflowDesigner.tsx` | **Resolved** |

### Verification Results
- **Automated Tests:** `npm test` **30/30 passed** (including 7 tests in `tests/step43-workflow-designer.test.ts`), `npm run lint` (0 errors), `npm run typecheck` (0 errors), `npm run build` (succeeded), `npm audit` (0 vulnerabilities).
- **Live Browser QA:** Headless Chromium (`chromium-1248` via `playwright-core`) verified `/designer` across `1440x900`, `1024x768`, and `390x844` (`11/11` checks passed, `0` console/page errors; screenshots `designer_empty.png`, `designer_active.png`, `designer_mobile.png`).
- **Deferred Scope:** Workflow draft `PUT`/`PATCH` persistence, loading/cloning existing server workflows into the designer, and workflow versioning remain outside Step 43.
