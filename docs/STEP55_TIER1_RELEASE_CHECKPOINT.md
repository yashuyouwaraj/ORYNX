# OrynX Step 55 — Tier 1 Release & Deployment Checkpoint

**Branch Baseline:** `feature/workflow-monitoring` (`c6ffa19ab772c55be95d917e3d5350846860da79`)  
**Main Baseline:** `3fc1fd29dd7739b9f65ddc51822edd663cfa0972` (untouched)  
**Scope:** Tier 1 Platform Assessment (Backend Services, Frontend Steps 40–54, PostgreSQL/Flyway, Redis, Kafka KRaft, Observability, Security, and Docker Compose).

---

## 1. Architecture & Service Inventory

| Component | Runtime / Tech | Port | Role in Tier 1 |
|---|---|---|---|
| `frontend` | Next.js 16.4.6 / React 19 / MUI + Tailwind | `3000` | Control plane UI (14 routes: `/`, `/workflows`, `/workflows/[id]`, `/schedules`, `/schedules/[id]`, `/workers`, `/designer`, `/templates`, `/integrations`, `/observability`, `/analytics`, `/organization`, `/permissions`) |
| `gateway-service` | Spring Cloud Gateway (Java 21 / Boot 3.5) | `8080` | Edge routing, RS256 JWKS JWT validation, Actuator boundary enforcement |
| `auth-service` | Spring Boot + PostgreSQL + Redis + Kafka | `8081` | User registration/login, RS256 JWT issuance + JWKS (`/.well-known/jwks.json`), key rotation, token revocation, RBAC (`USER`/`ADMIN`) |
| `orchestrator-service` | Spring Boot + PostgreSQL + Redis + Kafka | `8082` | Workflow CRUD, `DagValidator`, transactional outbox relay, Redis admission control & locks, STOMP WebSocket, Tenant Secrets (`/api/v1/secrets`), analytics & performance APIs |
| `planning-service` | Spring Boot + WebClient | `8083` | AI-assisted workflow plan generation via NVIDIA NIM API (`NVIDIA_API_KEY`) |
| `execution-service` | Spring Boot + PostgreSQL + Kafka | `8084` | Worker pool, task handlers (`NOOP`, `ECHO`, `TRANSFORM`, `SIMULATED`, `HTTP_CALL`), SSRF guard, secret resolution, lease/heartbeat + generation fencing, outbox relay |

> **Repository Note:** At this Tier 1 checkpoint, `services/` also contained `memory-service`, `observability-service`, `realtime-service`, and `task-engine-service` directories which were inactive/not wired into `docker-compose.yml` or `.github/workflows/ci.yml` (`task-engine-service` has since been retired as an empty placeholder, not an active or planned deployable service: `orchestrator-service` owns task lifecycle, assignment, and dispatch, and `execution-service` owns DAG task execution, handlers, leases/fencing, retries, and runtime behavior; `observability-service` has also been retired as a placeholder, not an active or planned deployable service: `monitoring/` and in-process OpenTelemetry/Micrometer/Actuator handle telemetry collection, storage, alerting, and dashboards, while `orchestrator-service` owns the user-scoped observability API and tenant-scoped trace correlation over `execution_events`).

---

## 2. Persistence, Messaging & Coordination

### PostgreSQL & Flyway Migrations
- **Database:** `postgres:17` (`orynx` database).
- **Schema Management:** `spring.jpa.hibernate.ddl-auto=validate` with isolated per-service Flyway history tables:
  - `auth-service`: `flyway_schema_history_auth` (`V1`, `V2`)
  - `orchestrator-service`: `flyway_schema_history_orchestrator` (`V1`–`V4`)
  - `execution-service`: `flyway_schema_history_execution` (`V1`, `V2`)
- **Safety:** Startup schema invariant verifiers validate critical constraints and indexes. Backup/restore drill scripts exist under `scripts/dr/`.

### Apache Kafka (KRaft)
- **Broker:** `apache/kafka:3.7.0` in single-node KRaft mode (`INTERNAL://kafka:9092`, `EXTERNAL://localhost:29092`).
- **Delivery Semantics:** **At-least-once** via transactional outbox + relay (`orchestrator-service`, `execution-service`), `acks=all`, `enable.idempotence=true`, manual immediate consumer acks, and Dead Letter Topics (DLT). Exactly-once end-to-end execution is **not** claimed; duplicate deliveries are mitigated by idempotency keys, task checkpoints, and generation fencing (`StaleWorkerExecutionException`).

### Redis
- **Store:** `redis:7` with AOF persistence (`--appendonly yes`).
- **Usage:** Workflow admission control (`FAIL_CLOSED` default, Lua scripts `admit_workflow.lua`, `release_workflow.lua`), distributed locks (`release_lock.lua` with lease TTL), and JWT revocation (`FAIL_CLOSED` default).

---

## 3. Security Posture
- **Authentication & Authorization:** Asymmetric RS256 JWTs signed by `auth-service` and verified via JWKS (`/.well-known/jwks.json`) at `gateway-service` and downstream services, with Redis-backed revocation and `USER`/`ADMIN` RBAC.
- **Secrets Vault:** `/api/v1/secrets` encrypts secret values with AES-GCM (`ORYNX_SECRETS_MASTER_KEY`, fail-closed when unset). `WorkflowService.validateSecretOwnership` verifies secret existence at workflow creation time; `DagValidator` restricts `{{secret:KEY}}` to `HTTP_CALL` headers/body.
- **SSRF Defense-in-Depth:** `SsrfProtectionValidator` enforces `http`/`https`, rejects URL `userInfo` credentials, blocks localhost/private/link-local/cloud-metadata IPs, pins resolved DNS `InetAddress` to prevent DNS rebinding, limits redirects to 3 hops with cross-origin `Authorization` stripping, and caps response bodies at 32 KB.
- **Supply Chain:** `frontend` `npm audit --omit=dev --audit-level=high` reported **0 vulnerabilities**.

---

## 4. Tier 1 Release Readiness Checklist

| Domain | Item | Classification | Verification Basis | Evidence / Notes |
|---|---|---|---|---|
| **Application** | Core workflow CRUD, Designer, Templates, Analytics | **VERIFIED WITH LIMITATIONS** | Source + Unit Tests + Build | 108/108 frontend tests, lint, typecheck, and Next.js production build (14 routes) pass; interactive browser QA & live E2E not run in Step 55. |
| **Application** | Integrations & Webhooks | **VERIFIED WITH LIMITATIONS** | Source + Unit Tests | `HTTP_CALL` & outbound webhooks supported; native connectors (`Planned`) and inbound webhooks (`Not implemented`) clearly disclosed. |
| **Reliability** | DAG validation, retries, outbox, lease fencing | **VERIFIED WITH LIMITATIONS** | Source + Unit/Testcontainers | `gateway-service` (113), `planning-service` (30), `auth-service` (28), `execution-service` (180), `orchestrator-service` (373) pass with `.github/workflows/ci.yml` exclusions (15 integration/actuator classes excluded); multi-container live failover not re-run in Step 55. |
| **Infrastructure** | PostgreSQL 17 + Flyway migrations | **VERIFIED** | Testcontainers Runtime | `Step32AuthFlywayPostgreSqlTest` & PostgreSQL 17 Testcontainers pass across `auth`, `execution`, and `orchestrator`; `ddl-auto=validate` enforced. |
| **Infrastructure** | Kafka KRaft & Redis coordination | **VERIFIED WITH LIMITATIONS** | Source + Config + Unit Tests | Lua scripts (`admit_workflow.lua`, `release_lock.lua`), outbox/DLT, and `FAIL_CLOSED` policies verified in source & unit tests; live multi-broker Kafka/Redis runtime not booted in Step 55. |
| **Infrastructure** | Docker Compose & `.env.example` | **VERIFIED WITH LIMITATIONS** | Config Validation | `validate-env.ps1` (`errors=0`) & `docker compose config -q` pass; dev defaults (`KAFKA_AUTO_CREATE_TOPICS_ENABLE=true`, `replication-factor=1`) are **not** production HA defaults. |
| **Security** | Auth, RBAC, Secrets Vault, SSRF, `npm audit` | **VERIFIED** | Source + Unit Tests + Audit | Verified across `gateway-service`, `auth-service`, `planning-service`, `execution-service`, and `npm audit --omit=dev --audit-level=high` (0 high/critical). |
| **Observability** | W3C traceparent, OTel, Prometheus, Grafana, Loki, Tempo | **VERIFIED WITH LIMITATIONS** | Source + Config + Unit Tests | Trace/correlation headers verified in unit/integration tests; full `--profile observability` stack not booted in Step 55. |
| **Deployment** | Production cloud deployment readiness | **NOT IMPLEMENTED** | Config + Docs | Requires managed HA Postgres/Redis/Kafka, TLS termination, external KMS, and Kubernetes/cloud IaC outside Tier 1 scope. |

---

## 5. CI Test Scope & Known Limitations
1. **CI Test Exclusions:** Following `.github/workflows/ci.yml`, 15 Spring context/full-broker integration classes were excluded during Maven runs (`auth-service`: 3, `execution-service`: 2, `orchestrator-service`: 10).
2. **Browser QA:** Interactive browser QA at `1440x900`, `1024x768`, and `390x844` was not executed on this host (Chrome DevTools remote debugging unavailable; Playwright not installed).
3. **Live Multi-Container E2E:** `scripts/release/verify-release.ps1` was not executed during Step 55.
4. **Analytics Scope:** Backend does not provide server-side date-range queries, time-series buckets, or global failure-category aggregation; `/analytics` date/status filters apply to a bounded fetched window (up to 100 workflows).
5. **Deployment Target:** Current Docker Compose topology is **Development & Local Integration Ready**; production deployment requires external HA data stores, TLS ingress, `KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`, and managed secret rotation.
