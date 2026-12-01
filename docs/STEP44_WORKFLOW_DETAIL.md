# Step 44 — Workflow Detail Experience (`/workflows/[id]`)

## 1. Architecture & Route Structure

- **Route:** `/workflows/[id]` (`src/app/workflows/[id]/page.tsx`) rendered inside Step 42 `AppShell`.
- **Route Safety:** `parseWorkflowIdParam()` validates positive integer IDs; invalid IDs (e.g. non-numeric or `<= 0`) render an accessible error page with navigation back to `/`.
- **Workspace Link:** The Workspace (`/`) graph header includes an `Inspect #<id>` button for the currently selected workflow.

---

## 2. Backend API Contracts Used

All requests route through `gateway-service` (`/api/v1/workflows/**`, `/api/v1/timeline/**`, `/api/v1/observability/**`) with W3C `traceparent` + `X-Request-ID` propagation and Bearer JWT authentication:

- `GET /api/v1/workflows/{id}` (`getWorkflowById`) — Workflow metadata, status (`CREATED|RUNNING|PAUSED|COMPLETED|FAILED|CANCELLED`), timestamps, owner `userId`.
- `GET /api/v1/workflows/{id}/tasks` (`getWorkflowTasks`) — Task definitions & execution state (`PENDING|RUNNING|RETRYING|COMPLETED|FAILED|SKIPPED|CANCELLED`), `dependsOn`, `retryCount/maxRetries`, `timeoutMs`, `configJson`, `outputJson`, `whenJson`, `retryPolicyJson`, `errorMessage`.
- `GET /api/v1/workflows/{id}/executions?page=&size=` (`getWorkflowExecutionsPage`) — Paginated execution history (`id`, `status`, `startedAt`, `completedAt`).
- `GET /api/v1/workflows/{id}/analytics` (`getWorkflowAnalyticsById`) — Execution count, success rate, average/fastest/slowest duration.
- `PATCH /api/v1/workflows/{id}/{start|pause|resume|cancel|retry}` (`triggerWorkflowAction`) — Contextual lifecycle controls gated by current `WorkflowStatus`.
- `GET /api/v1/timeline/workflows/{id}` (`WorkflowTimeline`) — Step 40 durable audit timeline with cursor pagination and filtering.
- WebSocket STOMP (`connectWebSocket`) — Real-time workflow and task status updates scoped to the viewed `workflowId`.

---

## 3. Core Components (`src/components/workflow-detail/`)

1. **`WorkflowDetailView.tsx`:** Orchestrates independent `Promise.allSettled` data loading (partial failures in analytics/executions do not block workflow/task inspection), `StatStrip` summary, contextual lifecycle actions, tabbed views, and responsive Inspector drawer.
2. **`ExecutionGraphView.tsx`:** Read-only React Flow inspection canvas (`nodesDraggable={false}`, `nodesConnectable={false}`) with `buildExecutionGraphLayout()` topological layering, `ExecutionTaskNode` status/timing/retry display, and upstream/downstream edge highlighting on selection. Distinguishes definition-only (`CREATED`) graphs from active/completed execution graphs.
3. **`TaskDetailInspector.tsx`:** Displays workflow overview when no task is selected, or full task diagnostics (timing window, retries, clickable upstream `dependsOn` keys, correlated `/observability?traceId=...` links, and sanitized JSON blocks).
4. **`ExecutionHistoryPanel.tsx`:** Paginated MUI `Table` with status badges, timestamps, computed durations, and row selection.
5. **`LogsAndErrorsPanel.tsx`:** Aggregates real task `errorMessage`s and `FAILURE`/`WARNING`/`RETRY` timeline events with trace links. Explicitly notes that raw container stdout/Loki log streaming is not exposed by a backend REST endpoint.

---

## 4. Security & Performance

- **JSON Sanitization (`src/utils/workflowDetailHelpers.ts`):** `sanitizeJsonPayload()` recursively redacts sensitive keys (`password`, `token`, `authorization`, `apiKey`, `secret`, `cookie`, etc.), Bearer tokens, and JWTs while preserving safe `{{secret:NAME}}` placeholder references. Oversized payloads are bounded at 8,192 characters.
- **No XSS / Raw HTML:** All JSON and error strings are rendered as React text inside `<pre>` / `<span>` blocks.
- **Bounded Retrieval:** Execution history is paginated (`size=10`), timeline uses cursor pagination (`size=20`/`30`), and no unbounded polling is used.

---

## 5. Verification & Known Limitations

- **Automated Tests:** `npm test` **36/36 passed** (including 6 new tests in `tests/step44-workflow-detail.test.ts`), `npm run lint` (0 errors, 0 warnings), `npm run typecheck` (0 errors), `npm run build` (succeeded), `npm audit` (0 vulnerabilities).
- **Live Browser QA:** Headless Chromium (`chromium-1248`) verified `/workflows/not-a-number` and `/workflows/42` across `1440x900`, `1024x768`, and `390x844` (`9/9` checks passed, `0` console/page errors; screenshots `workflow_detail_desktop.png`, `workflow_detail_mobile.png`).
- **Known Limitations:**
  - Raw container stdout/Loki log streaming is not exposed by a backend REST endpoint and is inspected via Grafana Tempo/Loki links.
  - Live authenticated data rendering requires running backend services and a valid Bearer JWT.
