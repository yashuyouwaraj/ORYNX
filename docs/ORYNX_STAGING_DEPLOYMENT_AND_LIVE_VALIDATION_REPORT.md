# ORYNX — Staging Deployment & Live Integration Validation Report

**Assessment Date:** 2026-12-16  
**Final Staging-Readiness Decision:** **`STAGING PREPARED`**

---

## 1. Executive Summary

This mission audited ORYNX's actual deployment artifacts, environment bindings, Docker Compose stack, Kubernetes manifests, database migration safety, and provider credential availability for staging.

**Key Findings:**
- **No remote staging environment or live external provider credentials exist in this workspace.** All `orynx-*` containers in local Docker Desktop are stopped (`Exited`), and `.env` does not contain `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, `ORYNX_CONNECTORS_OAUTH_STATE_SECRET`, `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`, GitHub App credentials, or Slack App credentials.
- **3 genuine staging configuration/network blockers were discovered and fixed:**
  1. Missing Spring property bindings in `orchestrator-service` and `execution-service` `application.properties` for Phase 2 Google OAuth / state signing and Phase 3 `CALL_WORKFLOW` internal client URL & auth token.
  2. Missing environment variable passthrough in `docker-compose.yml` and `.env.example` for `orchestrator-service` and `execution-service`.
  3. Missing ConfigMap keys, Secret template placeholders, and Kubernetes `NetworkPolicy` ingress/egress rules (`execution-service` -> `orchestrator-service:8082`) in `infra/kubernetes/`.
- **Validation:** `docker compose config --quiet` exited `0`, `python infra/scripts/validate-kubernetes.py` validated all **59** Kubernetes resources cleanly, and targeted backend regression suites (`execution-service` 14/14, `orchestrator-service` 9/9) passed after all config changes.

Because no remote staging cluster or live external provider accounts were available, **no staging deployment or live provider OAuth/webhook execution was performed**. The honest status is **`STAGING PREPARED`**.

---

## 2. Staging Environment Description

| Dimension | Observed Workspace State |
|---|---|
| **Host / OS** | Windows local workstation with Docker Desktop (`Server Version: 29.8.1`). |
| **Local Compose Stack (`docker-compose.yml`)** | 11 core containers (`postgres:17`, `redis:7`, `apache/kafka:3.7.0`, `auth-service`, `gateway-service`, `orchestrator-service`, `execution-service`, `planning-service`, `memory-service`, `realtime-service`, `frontend`) + 8 monitoring containers (`prometheus`, `grafana`, `alertmanager`, `tempo`, `loki`, `otel-collector`, `kafka-exporter`, `redis-exporter`) currently `Exited`; `orynx-postgres-exporter-1` is `Up (healthy)`. |
| **Kubernetes Manifests (`infra/kubernetes/`)** | 59 validated resources (`00-namespace.yaml` through `60-network-policies.yaml`). No remote kubeconfig/staging cluster was targeted. |
| **External Provider Accounts** | None configured in `.env` or Kubernetes secrets. |

---

## 3. Configuration Checklist (Variable Names Only — No Secret Values)

| Variable / Property | Purpose | Required for Staging | Validation Status |
|---|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | PostgreSQL 17 connection & Flyway credentials | **REQUIRED** | Bound in `docker-compose.yml`, `application.properties`, `15-secrets.template.yaml` |
| `ORYNX_SECRETS_MASTER_KEY` | AES-256-GCM key for connector credentials & signing secrets (must stay distinct from `ORYNX_HTTP_CALL_VAULT_MASTER_KEY` and stable across restarts) | **REQUIRED** | Bound in `docker-compose.yml`, `application.properties`, `15-secrets.template.yaml` |
| `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` (`orynx.connectors.oauth-state-secret`) | HMAC-SHA256 signing/verification for OAuth CSRF `state` | **REQUIRED** | **Fixed**: bound in `application.properties`, `docker-compose.yml`, `.env.example`, `15-secrets.template.yaml` |
| `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` (`orynx.internal.service-auth-token`) | `X-Service-Auth` for `/api/v1/internal/**` (`CALL_WORKFLOW`, ownership checks) | **REQUIRED** | **Fixed**: bound in `execution-service` `application.properties`, `docker-compose.yml`, `15-secrets.template.yaml` |
| `ORYNX_ORCHESTRATOR_BASE_URL` / `ORCHESTRATOR_SERVICE_URL` | `execution-service` -> `orchestrator-service` `CALL_WORKFLOW` URL | **REQUIRED** | **Fixed**: bound in `execution-service` `application.properties`, `docker-compose.yml`, `10-configmaps.yaml` |
| `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET` | Real Google OAuth2 for Gmail, Sheets, Drive | **REQUIRED for Google** | **Fixed** binding; **missing** actual credentials in `.env` |
| `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI`, `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` | Staging HTTPS OAuth callback & UI redirect URLs | **REQUIRED for Google** | **Fixed**: bound in `application.properties`, `docker-compose.yml`, `10-configmaps.yaml` |
| `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` / `JWT_SECRET` | RS256 JWKS signing & verification | **REQUIRED** | Bound in `docker-compose.yml` & `15-secrets.template.yaml` |
| `NVIDIA_API_KEY` | AI planning service | **REQUIRED** | Bound in `docker-compose.yml` & `15-secrets.template.yaml` |

---

## 4. Database & Migration Status

- **PostgreSQL Compatibility:** `postgres:17` (`docker-compose.yml` & `infra/kubernetes/20-infrastructure/postgres.yaml`).
- **Flyway Migrations:** `V1`–`V19` (`V19__add_github_connector.sql`) validated via Testcontainers PostgreSQL 17 with `spring.jpa.hibernate.ddl-auto=validate`, `spring.flyway.validate-on-migrate=true`, and `orynx.schema.verify-invariants=true`.
- **Constraints Verified:** `uk_connector_delivery_idemp` (`(subscription_id, external_event_id)`), trigger idempotency constraints, `workflow_executions` chaining columns (`parent_execution_id`, `chain_depth`, `trigger_source`), and `human_waits` timer expiry columns.
- **Backup & Recovery Scripts Present:** `scripts/dr/pg-backup.ps1` / `.sh`, `pg-restore.ps1` / `.sh`, `pg-verify.ps1` / `.sh`, `dr-drill.ps1` / `.sh`. No staging database was mutated or dropped.

---

## 5. Deployment Actions & Image Identifiers

- **Remote Staging Deployment Executed:** **None** (no staging cluster/host exists in workspace; local compose containers remain stopped).
- **Local Docker Images Present (from prior builds):** `orynx-auth-service`, `orynx-gateway-service`, `orynx-orchestrator-service`, `orynx-execution-service`, `orynx-planning-service`, `orynx-memory-service`, `orynx-realtime-service`, `orynx-frontend` (note: images should be rebuilt after the `InternalOwnershipController`, `DagExecutionCoordinator`, and `application.properties` changes before starting staging).
- **Deployment Config Validation:**
  - `docker compose config --quiet` -> **exit `0`**.
  - `python infra\scripts\validate-kubernetes.py` -> **`PASSED: 59 resources validated across 11 workloads, 11 services, 9 configmaps, 7 secret templates, 6 HPAs, 1 ingresses, 13 network policies`**.

---

## 6. Service Health Matrix

| Service | Port | Readiness Probe | Local Container Status | K8s Manifests & NetPol |
|---|---|---|---|---|
| `auth-service` | 8081 | `/actuator/health/readiness` | `Exited (143)` | Validated |
| `gateway-service` | 8080 | `/actuator/health/readiness` | `Exited (143)` | Validated |
| `orchestrator-service` | 8082 | `/actuator/health/readiness` | `Exited (143)` | **Fixed** (`execution-service` ingress `8082` added) |
| `execution-service` | 8084 | `/actuator/health/readiness` | `Exited (143)` | **Fixed** (`orchestrator-service` egress `8082` + env added) |
| `planning-service` | 8083 | `/actuator/health/readiness` | `Exited (143)` | Validated |
| `memory-service` | 8086 | `/actuator/health/readiness` | `Exited (143)` | Validated |
| `realtime-service` | 8085 | `/actuator/health/readiness` | `Exited (143)` | Validated |
| `frontend` | 3000 | HTTP `/` | `Exited (143)` | Validated |

---

## 7. Authentication & Security Results

- **Automated Verification (Prior + Current Session):**
  - `JwtAuthenticationFilterTest`: verified OAuth callback (`/api/v1/connectors/oauth/*/callback`) and ingress (`/api/v1/connectors/ingress/**`) bypass JWT while `/api/v1/connectors/oauth/*/authorize` rejects unauthenticated calls (`401`), and client-supplied `X-User-Id`/`X-Service-Auth` headers are stripped.
  - `CrossPhaseRuntimeValidationPostgreSqlTest`: verified cross-tenant `404` isolation on connector connections/subscriptions/deliveries and confirmed zero secret material in list/delivery API responses.
- **Live Staging Smoke Test:** Pending staging deployment.

---

## 8. Phase 1 Live Workflow Results

- **Automated PG17 Evidence:** All 13 Phase 1 PostgreSQL 17 test classes (**92/92** tests) passed in the prior validation session (manual idempotency, cron/schedule lease recovery, webhooks, forms, workflow chaining, trigger provenance).
- **Live Staging Workflow Execution:** **Not executed** (no running staging stack).

---

## 9. Phase 2 Provider Verification Matrix

| Provider | Automated Fixture / PG17 Status | Live Provider Status | Missing Dependency |
|---|---|---|---|
| **GitHub** | Unit + PG17 + MockMvc Verified | **`NOT LIVE-VERIFIED`** | Staging GitHub App / repo webhook URL & secret |
| **Gmail** | Unit + PG17 + Mocked HttpExecutor Verified | **`NOT LIVE-VERIFIED`** | `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, staging mailbox |
| **Google Sheets** | Unit Verified | **`NOT LIVE-VERIFIED`** | `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, staging sheet |
| **Google Drive** | Unit Verified | **`NOT LIVE-VERIFIED`** | `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, staging folder |
| **Slack** | Unit + PG17 + MockMvc Verified | **`NOT LIVE-VERIFIED`** | Staging Slack App signing secret & workspace |
| **Microsoft Excel / OneDrive** | Explicitly Disabled | **`COMPATIBLE_NOT_IMPLEMENTED`** | Out of scope for Phase 2 |

---

## 10. Phase 3 Runtime Results & 11. Restart & Recovery Evidence

- **Automated Runtime & Restart Recovery:** Verified in `Phase3DagRuntimeE2eTest` (**5/5** tests, including `E2E 1`, `E2E 2/8` non-blocking `WAIT` pause + `DagExecutionCoordinator` `RESUME` across simulated worker restart, `E2E 5`, `E2E 6`, `E2E 7`) and `CrossPhaseRuntimeValidationPostgreSqlTest` (**3/3** PG17 tests, including `E2E 3/9` `CALL_WORKFLOW` linkage/cycle/depth guards, `E2E 4` Slack replay/isolation, and `E2E 8` `HumanWait` expiry/idempotent scan).
- **Live Container Restart Recovery:** Pending running staging stack.

---

## 12. Observability Status

- **Configured in `docker-compose.yml` & `infra/kubernetes/`:** OpenTelemetry Java agent (`OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4317`), MDC capture (`correlationId,requestId,workflowId,executionId,eventId,workerId,attemptNumber,errorCategory`), Prometheus metrics on port `9100`, Grafana, Tempo, Loki, Alertmanager, and `postgres-exporter` (currently `Up (healthy)` locally).
- **Live Staging Observability Check:** Pending running staging stack.

---

## 13. Performance Measurements

- **Measured Local Test Latencies (after config updates):**
  - `Phase3DagRuntimeE2eTest` `E2E 1` (`DATA_MAP -> IF_ELSE -> branch -> MERGE`): **60 ms**.
  - `Phase3DagRuntimeE2eTest` `E2E 2` (`WAIT` pause without thread sleep): **12 ms**.
  - `CrossPhaseRuntimeValidationPostgreSqlTest` (3 PG17 E2E scenarios + Spring context + Flyway V1–V19): **36.87 s**.
- **Live Staging Concurrency / Throughput:** Not measured (no running staging stack).

---

## 14. Defects Found & Fixes Implemented

| # | Severity | Root Cause | Minimal Fix | Verification |
|---|---|---|---|---|
| **1** | **HIGH** | `orchestrator-service` and `execution-service` `application.properties` lacked explicit bindings for `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, `ORYNX_CONNECTORS_*`, `ORYNX_ORCHESTRATOR_BASE_URL`, and `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`. | Added Spring property bindings in both `application.properties` files. | `Phase3TaskHandlersTest,Phase3DagRuntimeE2eTest` (14/14), `ConnectorProvidersUnitTest,CrossPhaseRuntimeValidationPostgreSqlTest` (9/9) |
| **2** | **HIGH** | `docker-compose.yml` and `.env.example` did not pass Phase 2 connector OAuth/state vars to `orchestrator-service` or `ORYNX_ORCHESTRATOR_BASE_URL` / `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` to `execution-service`. | Wired env vars in `docker-compose.yml` and documented placeholders in `.env.example`. | `docker compose config --quiet` (exit `0`) |
| **3** | **HIGH** | `infra/kubernetes/10-configmaps.yaml`, `15-secrets.template.yaml`, and `60-network-policies.yaml` lacked Phase 2/3 keys and blocked `execution-service` -> `orchestrator-service:8082` egress/ingress for `CALL_WORKFLOW`. | Added ConfigMap/Secret template keys and `execution-service` <-> `orchestrator-service:8082` NetworkPolicy rules. | `python infra\scripts\validate-kubernetes.py` (`PASSED: 59 resources validated`) |

---

## 15. Regression Test Results (After Final Edits)

| Scope | Exact Command | Observed Result |
|---|---|---|
| **Docker Compose Validation** | `docker compose config --quiet` | **Exit `0`** |
| **Kubernetes Manifest Validation** | `python infra\scripts\validate-kubernetes.py` | **Exit `0` — 59 resources validated** |
| **Execution Service (Phase 3 + E2E)** | `cmd /c "cd /d services\execution-service && mvnw.cmd -B test -Dtest=Phase3TaskHandlersTest,Phase3DagRuntimeE2eTest"` | **Tests run: 14, Failures: 0, Errors: 0, Skipped: 0 (BUILD SUCCESS)** |
| **Orchestrator Service (Connectors + PG17 E2E)** | `cmd /c "cd /d services\orchestrator-service && mvnw.cmd -B test -Dtest=ConnectorProvidersUnitTest,CrossPhaseRuntimeValidationPostgreSqlTest"` | **Tests run: 9, Failures: 0, Errors: 0, Skipped: 0 (BUILD SUCCESS)** |

---

## 16. Remaining Blockers (To Reach `STAGING DEPLOYED AND SMOKE-TESTED` / `STAGING FULLY VERIFIED`)

1. Provision a target staging environment (Docker Compose host or Kubernetes cluster) and rebuild service images (`docker compose build`) with the latest Phase 1–3 + config fixes.
2. Inject strong, unique staging secrets into `.env` / Kubernetes Secrets (`ORYNX_SECRETS_MASTER_KEY`, `ORYNX_CONNECTORS_OAUTH_STATE_SECRET`, `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`, `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM`, `NVIDIA_API_KEY`, `POSTGRES_PASSWORD`).
3. Configure authorized staging OAuth/webhook accounts (`GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, GitHub App/repo webhook, Slack App signing secret) with staging HTTPS callback URLs.
4. Execute `scripts/dr/pg-backup.ps1` before cutover, run `scripts/smoke/smoke-test.ps1`, and run live provider smoke tests.

---

## 17. Rollback & Recovery Instructions

- **Database Rollback:** `V19__add_github_connector.sql` is additive (`connector_connections`, `connector_subscriptions`, `connector_deliveries`). Before any staging upgrade, snapshot PostgreSQL using `scripts/dr/pg-backup.ps1` (or `.sh`) and verify with `scripts/dr/pg-verify.ps1`. Restore via `scripts/dr/pg-restore.ps1` only if needed; never rewrite `flyway_schema_history_*`.
- **Service Rollback:** Roll back container image tags in `docker-compose.yml` or Kubernetes `Deployment` (`kubectl rollout undo deployment/<svc> -n orynx`) and restart dependent services. Keep `ORYNX_SECRETS_MASTER_KEY` unchanged across rollbacks.

---

## 18. Git Safety State

- `git diff --cached --name-only` is **empty** (0 staged files, 0 commits, 0 pushes, 0 destructive DB/Git operations; `.env` was never modified or exposed; all pre-existing user changes preserved).

---

## 19. Live Provider Credential Dependencies

- **Google (Gmail, Sheets, Drive):** `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` (registered in Google Cloud Console), `ORYNX_CONNECTORS_OAUTH_STATE_SECRET`.
- **GitHub:** Staging repository webhook pointing to `https://<staging-gateway>/api/v1/connectors/ingress/github/<subscriptionKey>` with one-time generated `signingSecret`.
- **Slack:** Staging Slack App Events API / Slash Command URL pointing to `https://<staging-gateway>/api/v1/connectors/ingress/slack/<subscriptionKey>` with Slack Signing Secret.

---

## 20. Final Staging-Readiness Decision

**Status: `STAGING PREPARED`**

All staging configuration bindings, Docker Compose env passthroughs, Kubernetes ConfigMaps/Secret templates/NetworkPolicies, and automated Phase 1–3 verification suites are complete and validated. Live staging deployment (`STAGING DEPLOYED`) and live external provider verification (`STAGING FULLY VERIFIED`) await target staging infrastructure and authorized external provider credentials.
