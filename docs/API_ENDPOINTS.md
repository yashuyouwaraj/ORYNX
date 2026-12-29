# OrynX API Endpoints

Postman and client reference for the OrynX platform. All external and frontend API traffic must route through the **API Gateway** on port `8080`.

## Network & Service Topology

| Component | Container Port | Inter-Service Route Property | Host Publication Boundary |
| :--- | :---: | :--- | :--- |
| API Gateway (`gateway-service`) | `8080` | Public Ingress | Published ingress (`8080:8080`) |
| Auth service (`auth-service`) | `8081` | `AUTH_SERVICE_URL` (default `http://localhost:8081`) | Internal Docker network (`expose: 8081`) or `127.0.0.1:8081:8081` for local debug |
| Orchestrator service (`orchestrator-service`) | `8082` | `ORCHESTRATOR_SERVICE_URL` (default `http://localhost:8082`) | Internal Docker network or `127.0.0.1:8082:8082` for local debug |
| Planning service (`planning-service`) | `8083` | `PLANNING_SERVICE_URL` (default `http://localhost:8083`) | Internal Docker network or `127.0.0.1:8083:8083` for local debug |
| Execution service (`execution-service`) | `8084` | Kafka internal worker (no HTTP ingress) | Internal Docker network or `127.0.0.1:8084:8084` for local debug |
| Realtime service (`realtime-service`) | `8085` | `REALTIME_WS_SERVICE_URL` (default `http://localhost:8085`) | Internal Docker network or `127.0.0.1:8085:8085` for local debug |
| Memory service (`memory-service`) | `8086` | `MEMORY_SERVICE_URL` (default `http://localhost:8086`) | Internal Docker network or `127.0.0.1:8086:8086` for local debug |

> **Security Note:** Backend services (`8081`–`8086`) listen on their default container interface so container-to-container calls (e.g. `http://auth-service:8081`, `http://orchestrator-service:8082`, `http://planning-service:8083`, `http://realtime-service:8085`, `http://memory-service:8086`) work across Docker bridge networks. Host exposure is controlled at the Docker port-publishing boundary: internal backend services and backing stores must use `expose` or bind host ports exclusively to `127.0.0.1` (never `0.0.0.0:<port>`). Spring Boot Actuator exposes only `/actuator/health`, `/actuator/health/liveness`, and `/actuator/health/readiness` (`GET`/`HEAD`) with health details suppressed.

## Gateway Endpoints (`http://localhost:8080`)

### Authentication & User Management

```text
GET  http://localhost:8080/api/v1/auth/health
POST http://localhost:8080/api/v1/users/register
POST http://localhost:8080/api/v1/users/login
GET  http://localhost:8080/api/v1/users/profile
GET  http://localhost:8080/api/v1/users/admin
```

Register and login request body:

```json
{
  "email": "user@example.com",
  "password": "password123"
}
```

### Workflows

```text
POST  http://localhost:8080/api/v1/workflows
GET   http://localhost:8080/api/v1/workflows
GET   http://localhost:8080/api/v1/workflows/{id}
GET   http://localhost:8080/api/v1/workflows/status/{status}
GET   http://localhost:8080/api/v1/workflows/{id}/tasks
GET   http://localhost:8080/api/v1/workflows/dashboard/summary
GET   http://localhost:8080/api/v1/workflows/{id}/executions
GET   http://localhost:8080/api/v1/workflows/{id}/analytics
PATCH http://localhost:8080/api/v1/workflows/{id}/start
PATCH http://localhost:8080/api/v1/workflows/{id}/cancel
PATCH http://localhost:8080/api/v1/workflows/{id}/pause
PATCH http://localhost:8080/api/v1/workflows/{id}/resume
PATCH http://localhost:8080/api/v1/workflows/{id}/retry
```

Create workflow request body:

```json
{
  "name": "Example workflow",
  "goal": "Process the customer request",
  "scheduledAt": null,
  "dependsOnWorkflowId": null
}
```

`GET /api/v1/workflows` supports Spring pagination parameters such as `?page=0&size=20&sort=id,desc`.

When `POST /api/v1/workflows` or `PUT /api/v1/workflows/{id}` includes a `tasks` array, each task accepts an optional `priority` (`LOW`, `NORMAL`, `HIGH`, or `CRITICAL`; defaults to `NORMAL` when omitted or blank). Clients read `priority` back from `GET /api/v1/workflows/{id}/tasks`, `GET /api/v1/workflows/{id}/executions/{executionId}/tasks`, and `GET /api/v1/workflows/{id}/versions/{versionNumber}` (legacy versions without stored priority normalize to `NORMAL`). Task priority is immutable on existing workflow versions and in-flight/historical executions; future runs can change task priority by creating a new workflow version via `PUT /api/v1/workflows/{id}`. Task priority orders ready tasks non-preemptively within an execution while preserving DAG dependencies and bounded concurrency.

### AI Workflow Endpoints

```text
POST http://localhost:8080/api/v1/ai/plan
POST http://localhost:8080/api/v1/ai/workflows
```

Request body:

```json
{
  "name": "AI workflow",
  "goal": "Process incoming support tickets",
  "scheduledAt": null
}
```

### Planning Endpoint

```text
POST http://localhost:8080/api/v1/plans
```

Request body:

```json
{
  "goal": "Process incoming support tickets"
}
```

### Monitoring, Analytics, Observability & Timeline

```text
GET http://localhost:8080/api/v1/platform/health
GET http://localhost:8080/api/v1/observability/overview
GET http://localhost:8080/api/v1/observability/traces/{traceId}
GET http://localhost:8080/api/v1/analytics
GET http://localhost:8080/api/v1/performance
GET http://localhost:8080/api/v1/performance/summary
GET http://localhost:8080/api/v1/performance/health
GET http://localhost:8080/api/v1/timeline/{workflowId}
GET http://localhost:8080/actuator/health
```

## Headers

For JSON requests:

```text
Content-Type: application/json
```

For protected endpoints, use the JWT returned by login:

```text
Authorization: Bearer YOUR_JWT_TOKEN
```

## Trigger Framework Endpoints (Phase 1)

### Schedules

```text
POST   http://localhost:8080/api/v1/schedules
GET    http://localhost:8080/api/v1/schedules
GET    http://localhost:8080/api/v1/schedules/{scheduleId}
PUT    http://localhost:8080/api/v1/schedules/{scheduleId}
DELETE http://localhost:8080/api/v1/schedules/{scheduleId}
POST   http://localhost:8080/api/v1/schedules/{scheduleId}/pause
POST   http://localhost:8080/api/v1/schedules/{scheduleId}/resume
GET    http://localhost:8080/api/v1/schedules/{scheduleId}/executions
GET    http://localhost:8080/api/v1/schedules/{scheduleId}/next-fire?count=5
GET    http://localhost:8080/api/v1/schedules/preview?cronExpression=...&timezone=UTC&count=5
```

Create schedule request body:
```json
{
  "workflowId": 1,
  "name": "Nightly batch",
  "cronExpression": "0 0 2 * * *",
  "timezone": "UTC",
  "enabled": true,
  "versionPolicy": "CURRENT_VERSION_AT_FIRE_TIME",
  "pinnedVersionNumber": null,
  "missedFirePolicy": "SKIP",
  "concurrencyPolicy": "FORBID_OVERLAPPING"
}
```

Update schedule request body (all fields optional, `expectedVersion` required for optimistic locking):
```json
{
  "name": "Updated name",
  "cronExpression": "0 0 3 * * *",
  "timezone": "UTC",
  "versionPolicy": "PINNED_VERSION",
  "pinnedVersionNumber": 2,
  "missedFirePolicy": "SKIP",
  "concurrencyPolicy": "FORBID_OVERLAPPING",
  "expectedVersion": 5
}
```

### Webhook Triggers

```text
POST   http://localhost:8080/api/v1/webhooks/triggers
GET    http://localhost:8080/api/v1/webhooks/triggers
GET    http://localhost:8080/api/v1/webhooks/triggers/{triggerId}
PUT    http://localhost:8080/api/v1/webhooks/triggers/{triggerId}
POST   http://localhost:8080/api/v1/webhooks/triggers/{triggerId}/rotate-secret
POST   http://localhost:8080/api/v1/webhooks/triggers/{triggerId}/enable
POST   http://localhost:8080/api/v1/webhooks/triggers/{triggerId}/disable
DELETE http://localhost:8080/api/v1/webhooks/triggers/{triggerId}
GET    http://localhost:8080/api/v1/webhooks/triggers/{triggerId}/deliveries
POST   http://localhost:8080/api/v1/webhooks/triggers/{triggerId}/test
```

Create webhook trigger request body:
```json
{
  "workflowId": 1,
  "triggerKey": "github-deploy",
  "name": "GitHub Deploy Hook",
  "eventType": "push",
  "signingSecret": "optional-custom-secret-min-16-chars",
  "replayWindowSeconds": 300
}
```

Update webhook trigger request body (all fields optional, at least one required):
```json
{
  "name": "Updated name",
  "eventType": "deployment",
  "replayWindowSeconds": 600
}
```

Rotate secret response (200 OK) includes one-time `signingSecret`:
```json
{
  "id": 1,
  "userId": 1,
  "workflowId": 1,
  "triggerKey": "github-deploy",
  "name": "GitHub Deploy Hook",
  "eventType": "deployment",
  "enabled": true,
  "replayWindowSeconds": 600,
  "createdAt": 1700000000000,
  "updatedAt": 1700000010000,
  "signingSecret": "new-generated-secret-hex"
}
```

**Note:** `signingSecret` is only returned on create (201) and rotate-secret (200). All other responses have `signingSecret: null`.

Update semantics (webhook `PUT` and form `PUT`): fields are optional, at least one must be provided, and absent/`null` fields are left unchanged. Immutable fields (`triggerKey`, `formKey`, `workflowId`, `signingSecret`) and any unknown field (e.g. `enabled` — use the enable/disable endpoints) are rejected with `400`. For form triggers, `description: \"\"` explicitly clears the description; omitting it leaves it unchanged.

Ingress endpoint (public, no auth):
```text
POST http://localhost:8080/api/v1/webhooks/ingest/{triggerKey}
Headers:
  X-Webhook-Signature: sha256=<hex>
  X-Webhook-Timestamp: <unix-seconds>
  X-Webhook-Delivery: <delivery-id>
  X-Webhook-Event-Type: <event-type> (optional, must match trigger eventType)
```

### Form Triggers

```text
POST   http://localhost:8080/api/v1/forms/triggers
GET    http://localhost:8080/api/v1/forms/triggers
GET    http://localhost:8080/api/v1/forms/triggers/{triggerId}
PUT    http://localhost:8080/api/v1/forms/triggers/{triggerId}
POST   http://localhost:8080/api/v1/forms/triggers/{triggerId}/enable
POST   http://localhost:8080/api/v1/forms/triggers/{triggerId}/disable
DELETE http://localhost:8080/api/v1/forms/triggers/{triggerId}
GET    http://localhost:8080/api/v1/forms/triggers/{triggerId}/submissions
POST   http://localhost:8080/api/v1/forms/triggers/{triggerId}/test
```

Create form trigger request body:
```json
{
  "workflowId": 1,
  "formKey": "contact-intake",
  "name": "Contact Intake Form",
  "description": "Collect customer inquiries",
  "fields": [
    { "name": "email", "label": "Work Email", "type": "email", "required": true },
    { "name": "company", "label": "Company", "type": "text", "required": true },
    { "name": "plan", "label": "Plan", "type": "select", "required": true, "options": ["starter", "pro", "enterprise"] }
  ]
}
```

Update form trigger request body (all fields optional, at least one required):
```json
{
  "name": "Updated name",
  "description": "Updated description",
  "fields": [
    { "name": "email", "label": "Work Email", "type": "email", "required": true },
    { "name": "company", "label": "Company", "type": "text", "required": false }
  ]
}
```

Public form metadata (no auth):
```text
GET http://localhost:8080/api/v1/forms/public/{formKey}
```

Public form submission (no auth, requires Idempotency-Key):
```text
POST http://localhost:8080/api/v1/forms/submit/{formKey}
Headers:
  Idempotency-Key: <unique-key>
Content-Type: application/json
```

### Trigger Facade

```text
GET http://localhost:8080/api/v1/workflows/{workflowId}/triggers?page=0&size=100
```

Returns aggregated schedules, webhooks, and forms for a workflow.

### Manual Executions

```text
POST http://localhost:8080/api/v1/workflows/{workflowId}/executions
Headers:
  Idempotency-Key: <unique-key> (optional but recommended)
Content-Type: application/json
{
  "versionNumber": 3,
  "input": { "key": "value" }
}
```

### Trigger Source Values

The `trigger_source` field on workflow executions indicates how the execution was started:

| Value | Description |
|-------|-------------|
| `MANUAL` | Started via `POST /api/v1/workflows/{id}/executions` |
| `SCHEDULE` | Started by a cron schedule |
| `WEBHOOK` | Started by an inbound webhook delivery |
| `FORM` | Started by a public form submission |
| `CHAIN` | Started by a workflow chain (parent execution) |
| `RETRY` | Started by a retry action |
| `HUMAN_WAIT_RESUME` | Resumed after human approval |
| `PAUSED_RESUME` | Resumed after pause |

Execution responses may include chain metadata: `parentExecutionId`, `triggerSource`, `chainDepth` (and related fields).  
`GET /api/v1/workflows/{workflowId}/executions/{executionId}/children` (authenticated) returns child executions triggered by that execution (owner-scoped).

All trigger endpoints require authentication (Bearer JWT). Webhook ingress and public form endpoints are unauthenticated but validated via HMAC and Idempotency-Key respectively.

### HTTP Synchronous Request/Response Start (Architectural Limitation)
ORYNX's execution runtime (`orchestrator-service` outbox -> Kafka -> `execution-service` leased DAG workers) is asynchronous by design. `POST /api/v1/workflows/{id}/executions` returns the created execution record immediately with `201/200`; synchronous HTTP response mapping waiting on DAG completion is not supported without a dedicated completion-wait channel and is intentionally not forced onto the async engine.

---

## Phase 2: Native App Connectors (`/api/v1/connectors`)

All management endpoints under `/api/v1/connectors` require Bearer JWT authentication and are strictly owner-scoped (`404` on cross-owner access).

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/api/v1/connectors/providers` | Bearer JWT | List supported providers (`GITHUB`, `GMAIL`, `GOOGLE_SHEETS`, `GOOGLE_DRIVE`, `SLACK`) and `MICROSOFT_ONEDRIVE` (Status: `DEVELOPMENT`, Implementation: `PRESENT`, Live integration: `DEFERRED`) |
| `GET` | `/api/v1/connectors/connections` | Bearer JWT | List owner connections (optional `?provider=`) |
| `POST` | `/api/v1/connectors/connections` | Bearer JWT | Create connection (credentials encrypted via AES-256-GCM; never returned in responses) |
| `DELETE` | `/api/v1/connectors/connections/{id}` | Bearer JWT | Revoke OAuth tokens (where supported), cascade-delete subscriptions, and disconnect |
| `GET` | `/api/v1/connectors/oauth/{provider}/authorize` | Bearer JWT | Generate Google OAuth 2.0 URL with least-privilege scopes and HMAC-signed CSRF `state` |
| `GET` | `/api/v1/connectors/oauth/{provider}/callback` | Public (signed `state`) | Exchange authorization code for encrypted tokens and redirect to `/integrations?connected={provider}` |
| `GET` | `/api/v1/connectors/subscriptions` | Bearer JWT | List trigger subscriptions (filterable by `provider`, `workflowId`, `connectionId`) |
| `POST` | `/api/v1/connectors/subscriptions` | Bearer JWT | Create subscription (returns one-time `signingSecret` for webhook providers; `null` thereafter) |
| `PUT` | `/api/v1/connectors/subscriptions/{id}` | Bearer JWT | Update workflow, event type, config, or poll interval |
| `POST` | `/api/v1/connectors/subscriptions/{id}/enable` | Bearer JWT | Enable subscription |
| `POST` | `/api/v1/connectors/subscriptions/{id}/disable` | Bearer JWT | Disable subscription |
| `POST` | `/api/v1/connectors/subscriptions/{id}/rotate-secret` | Bearer JWT | Rotate webhook signing secret (old secret invalidated immediately; new secret returned once) |
| `DELETE` | `/api/v1/connectors/subscriptions/{id}` | Bearer JWT | Delete subscription |
| `POST` | `/api/v1/connectors/subscriptions/{id}/test` | Bearer JWT | Safe dry-run validation & normalized payload preview (no DB/outbox/Kafka side effects) |
| `GET` | `/api/v1/connectors/subscriptions/{id}/deliveries` | Bearer JWT | Paginated delivery history (`status`, `executionId`, `attemptCount`, `maxAttempts`, `nextAttemptAt`, `failureReason`) |
| `POST` | `/api/v1/connectors/ingress/github/{subscriptionKey}` | Public (`X-Hub-Signature-256`) | Raw-body HMAC-SHA256 verified GitHub webhook ingress (`X-GitHub-Delivery` deduplicated) |
| `POST` | `/api/v1/connectors/ingress/slack/{subscriptionKey}` | Public (`X-Slack-Signature`) | Raw-body HMAC-SHA256 verified Slack Events API / Slash Command ingress (300s replay window + `url_verification`) |

### Supported Connector Events & Trigger Sources
- **GitHub** (`CONNECTOR_GITHUB`, Webhook): `issues.opened`, `issues.closed`, `pull_request.opened`, `pull_request.closed` (distinguishes `merged: true/false`), `push`, `workflow_run.completed`.
- **Gmail** (`CONNECTOR_GMAIL`, Polling >=15s): `gmail.message.received` (filters: `sender`, `subject`, `label`, `query`).
- **Google Sheets** (`CONNECTOR_GOOGLE_SHEETS`, Polling >=15s): `sheets.row.created`, `sheets.row.updated` (`spreadsheetId`, `worksheetName`, `keyColumn`, `filterColumn`/`filterValue`).
- **Google Drive** (`CONNECTOR_GOOGLE_DRIVE`, Polling >=15s): `drive.file.created`, `drive.file.changed` (`folderId`, `mimeTypes`).
- **Slack** (`CONNECTOR_SLACK`, Webhook): `slack.message.received`, `slack.command.received` (`channelId`, `commandName`, `textPrefix`).

---

## Phase 3: Workflow-Building Essentials & Internal Call-Workflow

- **Task Types (`DagValidator` + `TaskHandlerRegistry`)**: `IF_ELSE`, `SWITCH`, `MERGE`, `LOOP`, `WAIT`, `CALL_WORKFLOW`, `DATA_MAP`, `CSV_PARSE`, `HTML_EXTRACT`.
- **Internal Call-Workflow Endpoint** (`POST /api/v1/internal/ownership/workflows/{targetWorkflowId}/call-workflow`): Protected by `X-Service-Auth` + `X-User-Id`; enforces owner isolation, cycle protection (self-invocation rejected), max chain depth `5`, and idempotent execution creation via `WorkflowService.startTriggeredExecution(..., "WORKFLOW_CHAIN")`.
- **Durable Wait Resume**: `WAIT` nodes pause via `WorkflowExecutionPausedEvent` with `expectedSignalName = "timer_wait_<taskKey>"` and auto-resume via `HumanWaitTimeoutScanner` -> `HumanWaitService.expireTimedOutWaits` -> `WorkflowService.resumeExecution` without sleeping worker threads.


### Synchronous HTTP Request/Response Triggers

Kept strictly separate from asynchronous webhooks (`/api/v1/webhooks/ingest/{triggerKey}`).

#### Management (JWT-authenticated, tenant-isolated)

```text
POST   http://localhost:8080/api/v1/http-triggers
GET    http://localhost:8080/api/v1/http-triggers?workflowId={id}&page=0&size=20
GET    http://localhost:8080/api/v1/http-triggers/{triggerId}
PUT    http://localhost:8080/api/v1/http-triggers/{triggerId}
POST   http://localhost:8080/api/v1/http-triggers/{triggerId}/enable
POST   http://localhost:8080/api/v1/http-triggers/{triggerId}/disable
POST   http://localhost:8080/api/v1/http-triggers/{triggerId}/rotate-key
DELETE http://localhost:8080/api/v1/http-triggers/{triggerId}
```

#### Invocation (synchronous request/response)

```text
GET|POST|PUT|PATCH http://localhost:8080/api/v1/http-triggers/invoke/{triggerKey}
```

- **Auth modes:**
  - `JWT`: `Authorization: Bearer <token>` (must match trigger owner; cross-tenant returns `403`).
  - `API_KEY`: `X-Trigger-Key: <key>` (constant-time check; never placed in URL; returned once on create/rotate).
- **Optional headers:** `Idempotency-Key` (deduplicates executions scoped to trigger), `X-Correlation-Id`.
- **Responses:**
  - `200..299` (configured `responseStatus`): workflow `COMPLETED`; headers `X-OrynX-Execution-Id`, `X-OrynX-Correlation-Id`; body `{ status, executionId, correlationId, workflowId, output }`.
  - `502 Bad Gateway`: workflow `FAILED`/`CANCELLED` (history preserved).
  - `504 Gateway Timeout`: exceeded `responseTimeoutMs` (1000–60000ms); execution continues in background and `executionId` is returned.
  - `400/401/403/404/405`: invalid body/fields, auth failure, cross-tenant, missing trigger, wrong HTTP method.
  - `429/503`: per-trigger `maxConcurrent` (1–50) exceeded, disabled trigger, or global waiter capacity reached.

Create request example:

```json
{
  "workflowId": 12,
  "triggerKey": "order-calc",
  "name": "Order Calc Sync",
  "httpMethod": "POST",
  "authMode": "API_KEY",
  "responseStatus": 200,
  "responseTimeoutMs": 15000,
  "maxConcurrent": 10,
  "responseFieldPath": "step1.total",
  "requiredFields": ["orderId"]
}
```


### Outbound Gmail Connector Actions (`GOOGLE_CONNECTOR` task type)

Executed through the existing `GOOGLE_CONNECTOR` task handler → `POST /api/v1/internal/ownership/connectors/connections/{connectionId}/execute` (`X-Service-Auth` + `X-User-Id`).

- **Supported operations:**
  - `GMAIL_LIST_MESSAGES` — read-only message search (`query`).
  - `GMAIL_SEND_MESSAGE` — RFC 2822 MIME send supporting `to`, `cc`, `bcc`, `subject`, `bodyText`/`body`, `bodyHtml` (multipart/alternative when both supplied).
  - `GMAIL_REPLY_MESSAGE` — fetches original message metadata (`messageId`), sets `threadId`, `In-Reply-To`, `References`, and `Re:` subject. Fails explicitly if original message or `threadId` is missing (never silently starts a new thread).
- **Required OAuth scopes (`GoogleOAuthService`):**
  - `https://www.googleapis.com/auth/gmail.readonly`
  - `https://www.googleapis.com/auth/gmail.send`
  - `https://www.googleapis.com/auth/userinfo.email`
- **Mandatory HITL Approval Guard:**
  - Both `GMAIL_SEND_MESSAGE` and `GMAIL_REPLY_MESSAGE` **require** a persisted `HumanWait` record with `waitType = APPROVAL`, `status = APPROVED`, and matching `userId` for the task's `executionId`.
  - Unapproved, pending, rejected, wrong-owner, or missing-`executionId` requests fail with `409 Conflict` (non-retryable) so retries/replays cannot bypass human approval.
- **Error classification:**
  - `400` validation / CRLF header injection / invalid email → non-retryable.
  - `401` expired/invalid OAuth token → non-retryable.
  - `403` insufficient OAuth scope or permission → non-retryable.
  - `404` missing original message → non-retryable.
  - `409` missing/unapproved HITL approval → non-retryable.
  - `429` / `5xx` Gmail API transient error → retryable by execution worker backoff.
- **Known limitations:**
  - Gmail API does not support a server-side `Idempotency-Key` header on `/messages/send`; duplicate sends across ambiguous network timeouts remain a provider-level limitation.
  - Attachments are not yet implemented in `buildMimeMessage`.
  - Live Gmail send/reply requires an authorized Google OAuth test connector account.


### Outbound Slack Connector Actions (`GOOGLE_CONNECTOR` / connector execute route)

Executed through `POST /api/v1/internal/ownership/connectors/connections/{connectionId}/execute` (`X-Service-Auth` + `X-User-Id`).

- **Supported operations:**
  - `SLACK_POST_MESSAGE` — `POST /chat.postMessage` (`channel`, `text`, optional `blocks`, `threadTs`, `replyBroadcast`).
  - `SLACK_REPLY_MESSAGE` — `POST /chat.postMessage` (requires `channel`, `threadTs`, `text`).
  - `SLACK_UPDATE_MESSAGE` — `POST /chat.update` (requires `channel`, `ts`, `text`, optional `blocks`).
  - `SLACK_ADD_REACTION` — `POST /reactions.add` (requires `channel`, `ts`, `emoji`/`name`; treats `already_reacted` idempotently).
- **Required OAuth scopes:**
  - `chat:write` for post, reply, and update.
  - `reactions:write` for reactions.
- **Mandatory HITL Approval Guard:**
  - All 4 outbound Slack actions require a persisted `HumanWait` with `waitType = APPROVAL`, `status = APPROVED`, and matching `userId` for the task's `executionId`.
  - Unapproved, pending, rejected, wrong-owner, or missing-`executionId` requests fail with `409 Conflict` (non-retryable).
- **Error classification:**
  - `401`/`403`, `invalid_auth`, `token_revoked`, `token_expired`, `account_inactive`, `not_authed`, `missing_scope` → `ConnectorUnauthorizedException` (non-retryable).
  - `channel_not_found`, `message_not_found`, `thread_not_found`, `not_in_channel` → `ConnectorNotFoundException` (non-retryable).
  - `429`/`ratelimited` (includes `Retry-After`), `5xx`, `internal_error`, `service_unavailable` → transient `RuntimeException` (retryable).
- **Known limitations:**
  - Slack Web API does not support a server-side idempotency key on `chat.postMessage` (at-least-once delivery on ambiguous network timeouts).
  - Live Slack acceptance requires an authorized Slack test workspace bot token.


### Outbound GitHub Connector Actions (`GOOGLE_CONNECTOR` / connector execute route)

Executed through `POST /api/v1/internal/ownership/connectors/connections/{connectionId}/execute` (`X-Service-Auth` + `X-User-Id`).

- **Supported operations:**
  - `GITHUB_CREATE_ISSUE` — `POST /repos/{owner}/{repo}/issues` (`owner`, `repo`, `title`, optional `body`, `labels`, `assignees`).
  - `GITHUB_COMMENT_ISSUE` — `POST /repos/{owner}/{repo}/issues/{issueNumber}/comments` (`owner`, `repo`, `issueNumber`, `body`).
  - `GITHUB_ADD_LABELS` — `POST /repos/{owner}/{repo}/issues/{issueNumber}/labels` (`owner`, `repo`, `issueNumber`, `labels`).
  - `GITHUB_CREATE_PULL_REQUEST_REVIEW` — `POST /repos/{owner}/{repo}/pulls/{pullNumber}/reviews` (`owner`, `repo`, `pullNumber`, `event` in `APPROVE`/`REQUEST_CHANGES`/`COMMENT`, `body` required for `REQUEST_CHANGES` and `COMMENT`).
- **Mandatory HITL Approval Guard:**
  - All 4 outbound GitHub actions require a persisted `HumanWait` with `waitType = APPROVAL`, `status = APPROVED`, and matching `userId` for the task's `executionId`.
  - Pending, rejected, wrong-owner, or missing-`executionId` requests fail with `409 Conflict` (non-retryable).
- **Error classification:**
  - `401` or non-rate-limit `403` → `ConnectorUnauthorizedException` (non-retryable).
  - `404` → `ConnectorNotFoundException` (non-retryable).
  - `400`/`422` → `ConnectorValidationException` (non-retryable).
  - Primary/secondary rate limits (`403` with `X-RateLimit-Remaining: 0`, `Retry-After`, or `"rate limit"` body, and `429`) and `5xx` → transient `RuntimeException` (retryable; includes `Retry-After`).
- **Known limitations:**
  - Approval binding strictly enforces `(executionId, userId, status=APPROVED, waitType=APPROVAL)`, non-expired `expiresAt`, exact `approvedOperation`, SHA-256 `approvedActionHash` (`orynx.connectors.hitl.strict-action-hash-binding=true` default), and atomic single-use consumption (`consumedAt` CAS on `human_waits.version`). Applies to all mutating actions across Gmail, Slack, GitHub, Google Sheets (`CREATE_SPREADSHEET`, `UPDATE_VALUES`), Google Drive (`CREATE_TEXT_FILE`), and Microsoft OneDrive/Excel. Because approval consumption commits before the external provider HTTP call, ambiguous network timeouts guarantee at-most-once authorization (requiring re-approval before retry) rather than claiming distributed exactly-once external delivery.
  - GitHub REST API does not offer a server-side idempotency key on issue/comment creation (at-least-once on ambiguous network timeout).
  - Live GitHub acceptance requires an authorized disposable test repository and token.


### Microsoft 365 Connector Actions (OneDrive & Excel via Microsoft Graph)

Executed through `POST /api/v1/internal/ownership/connectors/connections/{connectionId}/execute` (`X-Service-Auth` + `X-User-Id`).

- **OAuth 2.0 (`MicrosoftOAuthService`):**
  - Entra ID authorization code flow with HMAC-signed CSRF state, tenant ID support, encrypted token storage (`ConnectorCredentialService`), and automatic refresh.
  - Least-privilege delegated scopes: `Files.ReadWrite`, `User.Read`, `offline_access`.
- **OneDrive actions:** `ONEDRIVE_LIST_FILES` (supports `nextLink` pagination), `ONEDRIVE_GET_FILE`, `ONEDRIVE_UPLOAD_FILE` (HITL), `ONEDRIVE_CREATE_FOLDER` (HITL), `ONEDRIVE_SEARCH_FILES`.
- **Excel actions:** `EXCEL_LIST_WORKSHEETS`, `EXCEL_READ_RANGE`, `EXCEL_WRITE_RANGE` (HITL), `EXCEL_APPEND_ROWS` (HITL), `EXCEL_CREATE_WORKBOOK` (HITL).
- **Security & HITL:**
  - Read ops require `Files.Read` or `Files.ReadWrite`; mutating ops require `Files.ReadWrite` AND cryptographically bound `APPROVED` `HumanWait` (`approvedOperation`/`approvedActionHash` checked when present) + emit sanitized `CONNECTOR_ACTION_*` audit events.
- **Error classification:** `401`/`403` → non-retryable auth/scope, `404` → non-retryable not found, `400` → non-retryable validation, `429` (`Retry-After` preserved) / `5xx` → retryable transient.
- **Status:** `DEVELOPMENT`
- **Implementation:** `PRESENT` (OAuth 2.0, CSRF replay-protected state, AES-256-GCM encrypted token storage, refresh logic, 10 Graph actions, HITL action-hash binding, and automated unit tests)
- **Live integration:** `DEFERRED`
- **Reason:** No Microsoft subscription or Entra application credentials are available.

---

## Phase 13 / Step 29: Internal `HTTP_CALL` Governance API

Executed synchronously by `execution-service` (`OrchestratorHttpGovernanceClient`) before secret decryption or socket dispatch (`HttpCallTaskHandler`).

- **Endpoint:** `POST /api/v1/internal/http-governance/authorize` (`orchestrator-service`, port `8082`)
- **Authentication:** Constant-time `X-Service-Auth` + positive `X-User-Id` enforced by `UserContextFilter` (never exposed through Gateway).
- **Authoritative resolution:** Principal from `UserContext`; ownership, status, and `execution_generation` from `workflow_executions`; mission from `missions` (spoofed `missionId` rejected `403 DENY_MISSION_MISMATCH`); single active organization from `enterprise_memberships` (`cfg.orgKey` treated as assertion only; missing/ambiguous/suspended/mismatched rejected fail-closed); approved `HumanWait` recovered from DB when `approvalWaitId` is omitted.
- **Zero-secret RPC:** Accepts sorted `secretRefs` (`{{secret:KEY}}` names) and dataflow-only body template; never transmits plaintext secrets or `Authorization` headers.
- **Responses:**
  - `200 OK` (`authorized=true`): allowed immediately or approved wait atomically consumed via `consumeApprovedWaitAtomically` CAS.
  - `202 Accepted` (`approvalRequired=true`): durable `PENDING` `human_waits` row created/reused idempotently with immutable binding (`approvedOperation`, `approvedActionHash`, `approvedPolicyVersion`, `approvedOrgId`, `requestedGeneration`).
  - `400`: invalid request payload.
  - `401`: missing/invalid `X-Service-Auth` or `X-User-Id`.
  - `403`: ownership, mission mismatch, domain/port/method policy deny, suspended org, expired approval, secret unavailable.
  - `409`: `DENY_PENDING_ACTION_CONFLICT`, `DENY_PENDING_POLICY_CONFLICT`, `DENY_POLICY_VERSION_CHANGED`, `DENY_ACTION_HASH_MISMATCH`, `DENY_STALE_GENERATION`, `DENY_APPROVAL_ALREADY_CONSUMED`, `DENY_APPROVAL_CONCURRENT_CONSUME`, `DENY_EXECUTION_NOT_ACTIVE`.
  - `503`: governance error/unavailable (caller fails closed `NOT_DISPATCHED`, `GOVERNANCE`, non-retryable).
- **Enterprise policy check:** `POST /api/v1/enterprise/orgs/{orgKey}/policy/check-http` (`EnterpriseController`).
- **Secrets revocation:** `POST /api/v1/secrets/{id}/revoke` (`SecretController`).
- **Implementation status:** `IMPLEMENTED` + `UNIT/INTEGRATION TESTED` (`DEPLOYMENT DEFERRED` on live stack; live DB remains at `V25`).
