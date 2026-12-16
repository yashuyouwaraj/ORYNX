# ORYNX — Local Staging Runtime Validation Report

**Assessment Date:** 2026-12-16  
**Environment:** Local Docker Compose (`docker-compose.yml`) on Windows + Docker Desktop (`postgres:17`, `redis:7`, `apache/kafka:3.7.0`, all 7 active backend services + `frontend`). No remote staging cluster exists.  
**Final Readiness Classification:** **`LOCAL_RUNTIME_VERIFIED`** (for local Compose end-to-end runtime, Phase 1–3 workflows, and restart recovery) / **`BLOCKED_ON_CREDENTIALS`** (for live external Google, GitHub App, and Slack OAuth/webhook provider verification).

---

## 1. Executive Summary

The ORYNX platform was backed up, built, started in the local Docker Compose environment, and verified end-to-end across all active microservices, PostgreSQL 17, Redis 7, Kafka 3.7.0, and Next.js frontend:
- **Database Backup:** Created non-destructive `pg_dump` custom archive (`194,238` bytes) with verified SHA-256 checksum prior to starting application services.
- **Builds & Stack Health:** Rebuilt `gateway-service`, `orchestrator-service`, `execution-service`, and `frontend` (`BUILD_VERIFIED`), and brought up all 12 containers (`postgres`, `redis`, `kafka`, `auth-service`, `planning-service`, `memory-service`, `orchestrator-service`, `execution-service`, `realtime-service`, `gateway-service`, `frontend`, `postgres-exporter`) to **`healthy`** status.
- **Live Local Runtime Validation (`LOCAL_RUNTIME_VERIFIED`):**
  - Official `scripts/smoke/smoke-test.ps1` passed all 7 gateway/auth/workflow/revocation checks.
  - Custom live E2E suite (`scripts/e2e/local-staging-e2e.ps1`) executed real persisted workflows through `gateway-service` -> `orchestrator-service` -> Outbox -> Kafka -> `execution-service` -> PostgreSQL 17, covering:
    - Manual execution + `Idempotency-Key` replay (`execId=52`).
    - `DATA_MAP` -> `IF_ELSE` -> `approve`/`reject` -> `MERGE` (`wfId=58`, `execId=52`).
    - `CSV_PARSE` -> `LOOP` -> `DATA_MAP` (`wfId=59`, `execId=53`).
    - `HTML_EXTRACT` -> `SWITCH` (`wfId=60`, `execId=54`).
    - `CALL_WORKFLOW` parent-to-child linkage via `X-Service-Auth` (`parentWfId=62`, `parentExecId=55`, `childWfId=61`, `childExecId=56`, `chainDepth=1`, `triggerSource=WORKFLOW_CHAIN`).
    - `WAIT` (`15s`) + live `docker compose restart execution-service` + durable auto-resume to `COMPLETED` (`wfId=63`, `execId=57`).
    - GitHub connector Gateway ingress with HMAC-SHA256 + `X-GitHub-Delivery` deduplication (`subId=1`, `execId=58`, `dup=True`) + graceful `400` rejection when Google OAuth credentials are absent.
    - Frontend HTTP `200` on `/`, `/workflows`, `/designer`, `/integrations`.

---

## 2. Initial Environment State

- **OS / Runtime:** Windows with Docker Desktop (`Server Version: 29.8.1`), `D:` free `63.56 GB`, `C:` free `33.62 GB`.
- **Pre-Mission Container State:** `orynx-postgres-exporter-1` was `Up 10 hours (healthy)`; all other `orynx-*` containers were `Exited`.
- **Pre-Mission `.env` Key Presence (Values Never Printed):** `POSTGRES_PASSWORD`, `SPRING_DATASOURCE_PASSWORD`, `ORYNX_SECRETS_MASTER_KEY`, `ORYNX_HTTP_CALL_VAULT_MASTER_KEY`, `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED`, and `NVIDIA_API_KEY` were `SET`; `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`, `ORYNX_CONNECTORS_OAUTH_STATE_SECRET`, `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET` were `EMPTY_OR_MISSING`.

---

## 3. Changes Made

- **Local `.env` Initialization (Non-Destructive):** Added cryptographically random 32-byte hex values for `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` and `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` only because both were empty; zero existing keys were modified or overwritten.
- **Added Live E2E Script:** [local-staging-e2e.ps1](file:///d:/Full%20Stack/Project/OrynX/scripts/e2e/local-staging-e2e.ps1) to exercise all live Phase 1–3 workflows, connector ingress, and `execution-service` restart recovery against `http://localhost:8080` and `http://localhost:3000`.
- **No source-code defects** were hit in the services during live Compose runtime (the `E2E2A` `{{tasks.loop1.output.count}}` vs `itemsProcessed` and PowerShell 1-element `@()` unrolling fixes were test-script fixes in `local-staging-e2e.ps1`).

---

## 4. Backup Location & Integrity Result

- **Backup Script Used:** `scripts/dr/pg-backup.ps1 -Container orynx-postgres-1`
- **Dump Artifact:** `D:\Full Stack\Project\OrynX\backups\postgres\orynx-orynx-20261216T170005Z-13960-9ccc.dump` (`194,238` bytes, duration `617 ms`)
- **Integrity Verification:** SHA-256 checksum (`a020169ffbf7...`) matched `.sha256` file (`SHA256_MATCH=True`).

---

## 5. Build Results by Service

| Service | Build Command | Classification |
|---|---|---|
| `gateway-service` | `docker compose build gateway-service orchestrator-service execution-service frontend` | **`BUILD_VERIFIED`** |
| `orchestrator-service` | Same as above | **`BUILD_VERIFIED`** |
| `execution-service` | Same as above | **`BUILD_VERIFIED`** |
| `frontend` | Same as above (Next.js 16.4.6 Turbopack, 23 routes) | **`BUILD_VERIFIED`** |

---

## 6. Container State & Health by Service

| Container | Status & Health | Classification |
|---|---|---|
| `orynx-postgres-1` | `Up 31 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-redis-1` | `Up 15 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-kafka-1` | `Up 15 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-auth-service-1` | `Up 15 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-planning-service-1` | `Up 14 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-memory-service-1` | `Up 14 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-orchestrator-service-1` | `Up 14 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-execution-service-1` | `Up About a minute (healthy)` (restarted during E2E4) | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-realtime-service-1` | `Up 13 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-gateway-service-1` | `Up 11 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-frontend-1` | `Up 11 minutes (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |
| `orynx-postgres-exporter-1` | `Up 11 hours (healthy)` | **`LOCAL_RUNTIME_VERIFIED`** |

---

## 7. Database Migration Status

- Queried `flyway_schema_history_orchestrator` on live `orynx-postgres-1`:
  - `19 | add github connector | t`
  - `18 | add trigger dispatch durability | t`
  - `17 | add form triggers | t`
  - `16 | add workflow chaining | t`
  - `15 | add execution idempotency key | t`

---

## 8. API & UI Verification

- **Smoke Test (`scripts/smoke/smoke-test.ps1`):** Gateway readiness, Auth health, user register (no `$2a$` hash leak), JWT login, `/api/v1/users/profile`, workflow create/list, and logout revocation (`401` on subsequent `/profile`) — **`LOCAL_RUNTIME_VERIFIED`**.
- **Frontend Routes (`http://localhost:3000`):** `/`, `/workflows`, `/designer`, `/integrations` all returned HTTP `200` — **`LOCAL_RUNTIME_VERIFIED`**.

---

## 9. Phase 1 Test & Runtime Evidence

- **Live Runtime:** Manual workflow creation, `Idempotency-Key` replay (`wfId=58`, `execId=52`, `idempReplay=52`, `triggerSource=MANUAL`, `status=COMPLETED`), and `WORKFLOW_CHAIN` provenance (`execId=56`) verified on running Compose stack (**`LOCAL_RUNTIME_VERIFIED`**).
- **Automated PG17 Suite:** All 13 Phase 1 PostgreSQL 17 test classes (**92/92**) covering cron/schedule leases, webhooks, forms, chaining, and outbox durability — **`AUTOMATED_TESTS_VERIFIED`**.

---

## 10. Phase 2 Connector Test Results & Live-Provider Status

| Provider | Live Local Compose Result | Automated / Fixture Result | Status Classification |
|---|---|---|---|
| **GitHub** | Connection + subscription + Gateway HMAC-SHA256 ingress + `X-GitHub-Delivery` dedup + execution `58` `COMPLETED` | Unit + PG17 + MockMvc verified | **`LOCAL_RUNTIME_VERIFIED`** (signed local ingress) / **`BLOCKED_ON_CREDENTIALS`** (real GitHub App) |
| **Gmail** | `GET /api/v1/connectors/oauth/GMAIL/authorize` rejected cleanly (`HTTP 400`) due to missing `GOOGLE_OAUTH_CLIENT_ID` | Unit + PG17 mocked `HttpExecutor` | **`BLOCKED_ON_CREDENTIALS`** |
| **Google Sheets** | Blocked on missing Google OAuth credentials | Unit fixture verified | **`BLOCKED_ON_CREDENTIALS`** |
| **Google Drive** | Blocked on missing Google OAuth credentials | Unit fixture verified | **`BLOCKED_ON_CREDENTIALS`** |
| **Slack** | Not live-tested against Slack workspace | Unit + PG17 + MockMvc verified | **`FIXTURE_INTEGRATION_VERIFIED`** / **`BLOCKED_ON_CREDENTIALS`** |
| **Microsoft Excel / OneDrive** | Intentionally disabled (`COMPATIBLE_NOT_IMPLEMENTED`) | N/A | **`NOT_VERIFIED`** (deferred) |

---

## 11. Phase 3 Node-by-Node & 12. Combined Workflow Execution Results

All 9 Phase 3 nodes executed end-to-end inside real running Docker containers (`orchestrator-service` -> Kafka -> `execution-service` -> PostgreSQL 17):
- **`LIVE E2E1`** (`wfId=58`, `execId=52`): `DATA_MAP` -> `IF_ELSE` -> `approve` (`COMPLETED`) / `reject` (`SKIPPED`) -> `MERGE` (`COMPLETED`) — **`LOCAL_RUNTIME_VERIFIED`**.
- **`LIVE E2E2A`** (`wfId=59`, `execId=53`): `CSV_PARSE` (quoted comma) -> `LOOP` (`COLLECT`) -> `DATA_MAP` (`itemsProcessed`) -> `COMPLETED` — **`LOCAL_RUNTIME_VERIFIED`**.
- **`LIVE E2E2B`** (`wfId=60`, `execId=54`): `HTML_EXTRACT` (`<script>` stripped, `data-tier` attr extracted) -> `SWITCH` (`gold_case`) -> `COMPLETED` — **`LOCAL_RUNTIME_VERIFIED`**.
- **`LIVE E2E3`** (`parentWfId=62`, `parentExecId=55`, `childWfId=61`, `childExecId=56`): `CALL_WORKFLOW` via `X-Service-Auth` -> `chainDepth=1`, `triggerSource=WORKFLOW_CHAIN`, `childStatus=COMPLETED` — **`LOCAL_RUNTIME_VERIFIED`**.
- **`LIVE E2E4`** (`wfId=63`, `execId=57`): `WAIT` (`15s`) -> `PAUSED` -> `execution-service` restart -> auto-resumed & `COMPLETED` — **`LOCAL_RUNTIME_VERIFIED`**.

---

## 13. Restart & Persistence Results

- Restarted `orynx-execution-service-1` (`docker compose restart execution-service`) while `execId=57` (`wfId=63`) was `PAUSED` in `WAIT`.
- `orynx-execution-service-1` returned to `healthy`, `HumanWaitTimeoutScanner` expired the timer wait, and `execId=57` resumed and reached `COMPLETED` with zero duplicate executions — **`LOCAL_RUNTIME_VERIFIED`**.

---

## 14. Security & Configuration Findings & 15. Known Defects / Blockers

- **Security Verified:** Gateway strips client `X-User-Id`/`X-Service-Auth`; logout revokes JWT in Redis (`401`); missing Google OAuth credentials fail cleanly (`400`) without crashing unrelated services; no secrets or password hashes appear in logs or API responses.
- **Unresolved Blockers for External Providers:** `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, GitHub App credentials, and Slack App signing secret are absent locally (**`BLOCKED_ON_CREDENTIALS`**).
- **Note:** `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED` is `SET` for local Compose; real staging/production must disable ephemeral dev keys and provide `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM`.

---

## 16. Exact Commands Executed & 17. Relevant Sanitized Log Excerpts

- `powershell -ExecutionPolicy Bypass -File .\scripts\dr\pg-backup.ps1 -Container orynx-postgres-1` -> exit `0`
- `docker compose build gateway-service orchestrator-service execution-service frontend` -> exit `0`
- `docker compose up -d postgres redis kafka auth-service planning-service memory-service orchestrator-service execution-service realtime-service gateway-service frontend` -> exit `0`
- `powershell -ExecutionPolicy Bypass -File .\scripts\smoke\smoke-test.ps1 -GatewayUrl http://localhost:8080 -AllowLocalhost` -> exit `0`
- `powershell -ExecutionPolicy Bypass -File ".\scripts\e2e\local-staging-e2e.ps1"` -> exit `0`

Sanitized runtime log excerpts (`execution-service` & `orchestrator-service`):
```text
execution-service-1  | "Marked workflow 58 as COMPLETED (gen=2) in coordination record" (trace_id=78cbe35355e3747f3d7e4446c692563e)
orchestrator-service-1 | "Workflow Completed -> Live E2E3 Child 20261216172942 (success=true, gen=2)"
orchestrator-service-1 | "Released workflow admission slot for workflow 61 (user=47)"
```

---

## 18. Git Working-Tree Safety Confirmation

- `git diff --cached --name-only` is **empty** (zero staged files, zero commits, zero pushes, zero `git reset`/`clean`, zero `docker compose down -v`, zero volume/DB deletions).

---

## 19. Final Readiness Classification

- **Local Staging-Like Runtime (Core Platform, Phase 1, Phase 3, Restart Recovery, Signed Local GitHub Ingress):** **`LOCAL_RUNTIME_VERIFIED`**
- **External OAuth / Live App Providers (GitHub App, Gmail, Google Sheets, Google Drive, Slack):** **`BLOCKED_ON_CREDENTIALS`**
- **Remote Staging / Production Deployment:** **`NOT_VERIFIED`** (no remote staging environment exists)
