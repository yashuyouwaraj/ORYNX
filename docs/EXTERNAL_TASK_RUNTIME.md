# OrynX Step 29 — Secure External Task Runtime (`HTTP_CALL`), SSRF Defense & Secrets Vault

## 1. Encrypted Secrets Vault
- **Storage**: `user_secrets` table (`id`, `user_id`, `secret_key`, `encrypted_value`, `iv`, `key_version`, `created_at`, `updated_at`), unique `(user_id, secret_key)`.
- **Cryptography**: `AesGcmSecretCipher` (`AES/GCM/NoPadding`, 128-bit authentication tag, unique 96-bit `SecureRandom` IV per write) behind the `SecretCipher` interface. Fails closed if `ORYNX_SECRETS_MASTER_KEY` is missing or not a valid 256-bit key.
- **API (`orchestrator-service`, routed via `gateway-service` `/api/v1/secrets/**`)**:
  - `POST /api/v1/secrets` — create/update secret; returns metadata only (`id`, `secretKey`, `keyVersion`, timestamps).
  - `GET /api/v1/secrets` — list caller's secret metadata only.
  - `DELETE /api/v1/secrets/{id}` — delete caller-owned secret.
- **Zero-Leakage Boundary**: Tasks reference secrets strictly via `{{secret:KEY}}`. Plaintext is never persisted in `config_json`, Kafka `WorkflowExecutionRequestEvent`, `workflow_task_checkpoints`, logs, or OTel spans, and is resolved strictly at runtime via `SecretResolver` in `execution-service`.

## 2. SSRF Defense-in-Depth (`SsrfProtectionValidator`)
- Permits only `http` and `https` schemes; blocks URL `userInfo` credentials, `localhost`, `*.local`, `*.internal`, cloud metadata hosts (`metadata.google.internal`, `169.254.169.254`), loopback (`127.0.0.0/8`, `::1`), RFC1918 private ranges (`10/8`, `172.16/12`, `192.168/16`), CGNAT (`100.64/10`), link-local (`169.254/16`, `fe80::/10`), IPv6 ULA (`fc00::/7`), multicast, unspecified (`0.0.0.0`, `::`), and IPv4-mapped IPv6 (`::ffff:0:0/96`).
- **DNS Rebinding Protection**: Validates all DNS records and returns a pinned `InetAddress`; `HttpCallTaskHandler` connects directly to the pinned IP over `Socket`/`SSLSocket` (with SNI + HTTPS hostname verification), never re-resolving DNS on connect.
- **Redirect Re-Validation**: Up to `orynx.execution.http.max-redirects=3` hops, each re-validated through `SsrfProtectionValidator`; strips `Authorization`, `Cookie`, `X-API-Key`, and **all custom headers containing resolved `{{secret:...}}` references** on cross-origin redirects.
- **Egress Policy**: Configurable `orynx.execution.http.allowed-hosts` and `orynx.execution.http.blocked-hosts`.

## 3. `HTTP_CALL` Handler & Retry Classification
- Supported methods: `GET`, `POST`, `PUT`, `PATCH`, `DELETE`.
- Bounded concurrency (`Semaphore(32)`), connect/read/total timeouts, guaranteed raw/TLS socket cleanup on handshake or setup failure, `32 KB` streaming response cap with strict `Content-Length` and chunked-encoding validation.
- **Stable Idempotency Key**: `Idempotency-Key: orynx-wf-{workflowId}-exec-{runExecutionId}-task-{taskKey}` (falling back to `orynx-wf-{workflowId}-task-{taskKey}` for legacy events without `executionId`). Bound to the logical run identity rather than fencing `generation`, so retries, crash recoveries, and pause/resume of the same run reuse the exact same key while explicit user `RETRY` produces a fresh key. External side effects remain at-least-once unless honored by the remote API.
- **Retryable (`retryable=true`)**: `408`, `429`, `500`, `502`, `503`, `504`, network/read timeouts, pool saturation.
- **Non-retryable (`retryable=false`)**: `400`, `401`, `403`, `404` (all other `4xx`), SSRF violations, unowned/missing secrets, invalid config, response >32 KB.

## 4. Observability & Frontend
- Bounded Micrometer metrics: `orynx.dag.http.requests{method,status_class}` and `orynx.dag.http.ssrf.blocked`.
- Secret-safe OTel attributes: `http.request.method`, `server.address`, `http.response.status_code`.
- Frontend `WorkflowGraph.tsx` renders an `HTTP` badge for `HTTP_CALL` task nodes.
