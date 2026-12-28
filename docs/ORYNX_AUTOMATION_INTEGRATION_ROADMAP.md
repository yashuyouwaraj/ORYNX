# ORYNX Automation & Integration Roadmap

**Purpose:** Preserve the agreed direction for expanding ORYNX toward an
n8n-style workflow automation platform. Use this as project context when
planning future implementation.

## Product direction

Grow ORYNX through a reliable trigger-and-integration framework, not by
attempting to add every integration at once.

Keep the distinction clear:

-   **Trigger:** starts a workflow (for example, a new email arrives).
-   **Action:** performs work after a workflow starts (for example, send
    an email or update a spreadsheet).
-   **Data/flow node:** transforms or routes data between steps (for
    example, IF, merge, or HTML extraction).

Do not label a capability as supported until its configuration, runtime
behavior, errors, and execution history are implemented and verified.

## Existing ORYNX context

The current project direction assigns workflow/task CRUD, DAG
validation, lifecycle/status, and dispatch to the orchestrator.
Execution runtime responsibilities belong in the existing execution
engine, including handlers, workers, leases/checkpoints, retries,
timeouts, and outbox delivery.

The retired `task-engine-service` and `observability-service`
placeholders should not be revived. Observability remains a capability,
with metrics/monitoring handled by the monitoring stack.

Previously discussed existing capabilities include scheduling, webhook
triggers, HTTP calls, and workflow execution. **Audit the current code
before assuming any capability is complete or wired end-to-end.**

## Trigger roadmap

### Phase 1 --- Core trigger framework

Prioritize:

1.  Manual run
2.  Schedule / cron
3.  Webhook
4.  Form submission
5.  Workflow-to-workflow invocation
6.  HTTP request/response start, if supported by the runtime model

The framework should provide consistent trigger configuration,
validation, activation/deactivation, test-event handling, execution
creation, and observable delivery/error status.

### Phase 2 --- First app connectors

Start with a focused set:

-   **Gmail:** new matching email; useful filters such as sender,
    subject, label, or query.
-   **Google Sheets:** new or updated row.
-   **Google Drive:** new or changed file.
-   **GitHub:** selected issue, pull-request, push, or workflow-run
    events.
-   **Slack or Telegram:** incoming message or command.
-   **Microsoft Excel / OneDrive (Microsoft Graph):**
    -   Status: `DEVELOPMENT`
    -   Implementation: `PRESENT` (Entra ID OAuth 2.0, CSRF replay-protected state, AES-256-GCM token storage, refresh logic, 10 OneDrive/Excel actions, HITL action-hash checks, and automated tests)
    -   Live integration: `DEFERRED`
    -   Reason: No Microsoft subscription or Entra application credentials are available.

Choose webhook subscriptions or polling per provider and event type. Do
not promise every event or operation from a provider at launch.

### Phase 3 --- Workflow-building essentials

Add the nodes that make triggers useful in real workflows:

-   IF / else and switch
-   Merge and loop
-   Wait / delay
-   Call workflow
-   Field mapping and JSON transformation
-   CSV parsing
-   HTML extraction

"HTML trigger" is not a standard trigger category. If the intended
feature is a form that starts a workflow, call it a **Form Trigger**. If
the feature fetches and parses a web page, implement it as an **HTTP +
HTML Extraction** step.

### Phase 4 --- Broader connector catalog

Expand based on user demand to additional databases, CRM/project
tools, storage, and app-specific events (Microsoft Graph / OneDrive remains
`DEVELOPMENT` with live integration `DEFERRED` pending Entra credentials). Avoid a large
shallow catalog of nonfunctional integrations.

## Initial recommended use cases

A practical first milestone could support:

-   New Gmail message → filter → human approval → send response or
    update a sheet.
-   New Google Sheets row → validate/transform → call an HTTP API.
-   Webhook received → branch by payload → execute workflow → report
    outcome.
-   Scheduled workflow → read data → process → write results.
-   Form submission → approval → follow-up action.

Treat these as target examples, not claims that all nodes already exist.

## Connector and trigger requirements

For each trigger/connector, define and verify:

-   Authentication and credential storage; never expose secrets in
    workflow JSON, logs, or client responses.
-   Required scopes and connection/disconnection behavior.
-   Trigger delivery model: webhook, polling, or manual invocation.
-   Event filtering and configuration validation.
-   Duplicate-event protection/idempotency.
-   Retry, timeout, rate-limit, and provider-error behavior.
-   Execution history, trace/correlation information, and useful failure
    messages.
-   Test event / sample payload support where practical.
-   Safe activation/deactivation and cleanup of subscriptions or polling
    jobs.
-   Documentation of supported events and limitations.

Use the existing execution engine and established ORYNX boundaries. Do
not create a parallel task engine or duplicate workflow lifecycle logic.

## Implementation guardrails

-   Start with a codebase audit and an architecture proposal before
    implementation.
-   Prefer reusable connector/trigger interfaces over provider-specific
    one-off paths.
-   Keep secrets server-side and use least-privilege OAuth scopes.
-   Preserve current workflow behavior, scheduling, approvals,
    authentication, observability, and UI routes unless a change is
    explicitly planned.
-   Add tests for configuration, event delivery, idempotency,
    errors/retries, and end-to-end execution.
-   Do not claim a provider integration works based only on a UI node or
    mocked event.
-   Do not commit, push, or change shared infrastructure unless
    explicitly authorized.

## Next step

Ask the coding agent to inspect the current trigger, scheduler, webhook,
credentials, execution-dispatch, and workflow-designer implementations.
Have it report what is already complete, what is partial or missing, and
propose a small Phase 1 implementation plan with files, interfaces,
tests, and risks. Do not begin a broad connector rollout before that
audit.
