# OrynX Step 59 — Webhook Triggers & Gateway Rate Limiting

## 1. Webhook Triggers & Secure Ingress (`orchestrator-service`)

### Persistence & Flyway Migration (`V10__add_webhook_triggers.sql`)
- **`webhook_triggers`:** Stores owner-scoped (`user_id`) webhook trigger definitions (`workflow_id`, `trigger_key`, `name`, `event_type`, `enabled`, `replay_window_seconds` `[30..3600]`, and AES-GCM encrypted signing secret `encrypted_secret`, `secret_iv`, `secret_key_version` via `SecretCipher`).
- **`webhook_deliveries`:** Durable delivery audit and idempotency table with `UNIQUE (trigger_id, delivery_id)` (`uk_webhook_delivery_idemp`), status `CHECK` (`ACCEPTED`, `DISPATCHED`, `DUPLICATE`, `FAILED`, `REJECTED`), `execution_id`, and sanitized `failure_reason`.
- **Startup Invariants:** Verified by `OrchestratorSchemaInvariantVerifier`.

### Management & Ingress API (`/api/v1/webhooks`)
Routed via `gateway-service` (`routes[18]`: `Path=/api/v1/webhooks/**` -> `orchestrator-service`):

| Method | Path | Auth | Behavior |
|---|---|---|---|
| `POST` | `/api/v1/webhooks/triggers` | JWT (`UserContext`) | Registers trigger for owned workflow; returns CSPRNG/validated `signingSecret` once (`201 Created`) |
| `GET` | `/api/v1/webhooks/triggers` | JWT (`UserContext`) | Lists caller's triggers (never returns `signingSecret`) |
| `GET` | `/api/v1/webhooks/triggers/{triggerId}` | JWT (`UserContext`) | Gets trigger (`404` on cross-user IDOR) |
| `POST` | `/api/v1/webhooks/triggers/{triggerId}/enable\|disable` | JWT (`UserContext`) | Enables/disables trigger |
| `DELETE` | `/api/v1/webhooks/triggers/{triggerId}` | JWT (`UserContext`) | Deletes trigger |
| `GET` | `/api/v1/webhooks/triggers/{triggerId}/deliveries` | JWT (`UserContext`) | Lists delivery audit history |
| `POST` | `/api/v1/webhooks/ingest/{triggerKey}` | HMAC-SHA256 | Verifies payload size (`<= 32 KB`), `X-Webhook-Timestamp` replay window, and `X-Webhook-Signature` (`sha256=<hex>` over `<timestamp>.<rawBody>`) before `X-Webhook-Event`/`X-Webhook-Delivery`/JSON validation; dispatches asynchronously via `WorkflowService.startExecution` (`202 Accepted`, `200 OK` on `DUPLICATE` dispatched delivery, `409 Conflict` if a prior delivery with the same ID `FAILED`) |

---

## 2. Distributed Gateway Rate Limiting (`gateway-service`)

- **Implementation:** `GatewayRateLimitService` + `GatewayRateLimitFilter` (`Order = 0`, running after `JwtAuthenticationFilter` at `-1` and `GatewayCorsConfig` at `HIGHEST_PRECEDENCE + 1`).
- **Distributed Store:** Atomic Redis Lua `INCR` + `PEXPIRE` fixed-window counter via `ReactiveStringRedisTemplate`, safe across multiple gateway replicas.
- **Tiers & Identities:**
  - `auth` (`/api/v1/users/login`, `/api/v1/users/register`): `orynx.rate-limit.auth-limit` (default `20` / `60s`), keyed by client IP.
  - `webhook_ingest` (`/api/v1/webhooks/ingest/**`): `orynx.rate-limit.webhook-ingest-limit` (default `60` / `60s`), keyed by `triggerKey` + client IP.
  - `api` (`/api/v1/**`): `orynx.rate-limit.api-limit` (default `120` / `60s`), keyed by verified `X-User-Id` (or client IP fallback).
- **Headers & Failures:** Sets `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset`; returns `429 Too Many Requests` + `Retry-After` when exceeded. When Redis is unavailable, `orynx.rate-limit.fail-closed=false` (default) allows traffic with `X-RateLimit-Status: degraded`, while `fail-closed=true` returns `503 Service Unavailable`.
