# OrynX Step 31 — Resilient Task Retry Engine & Runtime Hardening

## 1. Per-Task Retry Policy Contract

Each task in a workflow definition may optionally specify a `retryPolicy` object alongside `maxRetries` (omitting `retryPolicy` preserves backward-compatible defaults):

```json
{
  "taskKey": "charge",
  "name": "Charge Customer",
  "taskType": "HTTP_CALL",
  "maxRetries": 3,
  "retryPolicy": {
    "initialBackoffMs": 500,
    "maxBackoffMs": 30000,
    "backoffMultiplier": 2.0,
    "jitter": true
  }
}
```

### Validation Bounds (`DagValidator` & `RetryBackoffCalculator`)

| Field | Type | Default | Allowed Range |
| :--- | :--- | :--- | :--- |
| `initialBackoffMs` | integer (ms) | `500` | `0` to `60000` |
| `maxBackoffMs` | integer (ms) | `30000` | `0` to `60000` (must be `>= initialBackoffMs`) |
| `backoffMultiplier` | number | `2.0` | `1.0` to `10.0` (finite) |
| `jitter` | boolean | `true` | `true` / `false` |

Unknown keys, negative values, NaN/Infinity, and values outside these bounds are rejected at workflow creation time (`400 Bad Request`).

## 2. Backoff, Full Jitter & HTTP `Retry-After` Semantics

- **Exponential Cap**: `cap = min(maxBackoffMs, initialBackoffMs * backoffMultiplier^(failedAttempt - 1))` with overflow protection.
- **Full Jitter**: When `jitter=true`, delay is uniformly sampled from `[0, cap]` to prevent thundering-herd retry storms.
- **HTTP `Retry-After` Respect (`429` / `503`)**:
  - Supports both **delta-seconds** (`Retry-After: 5`) and **RFC 1123 HTTP-date** (`Retry-After: Fri, 27 Nov 2026 12:00:12 GMT`).
  - Effective delay is `max(computedBackoffMs, min(parsedRetryAfterMs, maxBackoffMs))`.
  - Huge/overflowing values are clamped to `maxBackoffMs`; expired dates yield `0ms`; negative or malformed headers are safely ignored.
- **Permanent Failures**: `400`, `401`, `403`, `404`, SSRF blocks, and invalid task configurations are marked non-retryable and fail immediately without sleeping.

## 3. Cooperative, Interruptible Retry Waits

Retry sleeps in `DagExecutionCoordinator` execute in bounded cooperative slices (max 100ms) and abort immediately with **zero extra attempts** when any of the following occurs:

- Workflow cancellation (`WorkflowCancellationRegistry`) -> outcome `CANCELLED_DURING_BACKOFF`
- Workflow pause (`WorkflowPauseRegistry`) -> outcome `PAUSED_DURING_BACKOFF`
- Lease / generation fencing loss (`ExecutionCoordinationService.isFenced`) -> outcome `FENCED_DURING_BACKOFF`
- Graceful worker pool shutdown or non-cancelled thread interruption -> outcome `SHUTDOWN_DURING_BACKOFF` (suppresses terminal/cancellation events so lease expiry and `ExecutionRecoveryScanner` recover the workflow cleanly)

## 4. Retry Observability

- **Timer**: `orynx.dag.task.retry.delay` tagged by `task_type` and `delay_source` (`RETRY_AFTER` when the bounded `Retry-After` hint exceeded computed backoff, otherwise `BACKOFF`). Not recorded if the retry wait is already aborted.
- **Counter**: `orynx.dag.task.retry.outcomes` tagged by `task_type` and `outcome` (`SUCCEEDED_AFTER_RETRY`, `EXHAUSTED`, `CANCELLED_DURING_BACKOFF`, `PAUSED_DURING_BACKOFF`, `FENCED_DURING_BACKOFF`, `SHUTDOWN_DURING_BACKOFF`).
- Retry logs never emit secret values, resolved headers, or sensitive URL query strings.

## 5. Production Compose & Secrets Vault Wiring

`docker-compose.yml` and `.env.example` wire:

- `ORYNX_SECRETS_MASTER_KEY` and `ORYNX_SECRETS_KEY_VERSION` into `orchestrator-service`
- `ORYNX_SECRETS_MASTER_KEY`, `ORYNX_EXECUTION_HTTP_*`, and `ORYNX_EXECUTION_DAG_DEFAULT_*` into `execution-service`

Secrets remain fail-closed when `ORYNX_SECRETS_MASTER_KEY` is empty, while non-secret workflows continue to operate normally.
