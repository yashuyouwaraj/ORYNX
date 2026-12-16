# OrynX

An event-driven workflow orchestration platform combining a Next.js 16 control plane, seven Spring Boot microservices, Kafka messaging, PostgreSQL with Flyway migrations, Redis distributed coordination, and a full OpenTelemetry/Prometheus/Grafana observability stack.

---

## Architecture

```mermaid
flowchart LR
    User[User / Browser] --> Frontend["Next.js Control Plane (:3000)"]
    Frontend --> Gateway["gateway-service (:8080)"]
    Frontend -. "STOMP / WS" .-> Gateway

    Gateway --> Auth["auth-service (:8081)"]
    Gateway --> Orchestrator["orchestrator-service (:8082)"]
    Gateway --> Planning["planning-service (:8083)"]
    Gateway --> Realtime["realtime-service (:8085)"]
    Gateway --> Memory["memory-service (:8086)"]

    Orchestrator --> Kafka[(Kafka)]
    Auth --> Kafka
    Execution["execution-service (:8084)"] --> Kafka
    Realtime --> Kafka

    Orchestrator --> Postgres[(PostgreSQL 17)]
    Auth --> Postgres
    Execution --> Postgres
    Memory --> Postgres

    Orchestrator --> Redis[(Redis 7)]
    Gateway --> Redis
    Auth --> Redis
    Execution --> Redis
    Planning --> Redis
    Realtime --> Redis
    Memory --> Redis

    Planning --> NVIDIA["NVIDIA NIM API (optional AI planning)"]
```

### Active Services (`services/`)

| Service | Port | Responsibility |
|---|---:|---|
| `gateway-service` | `8080` | Edge API gateway routing, JWT enforcement, rate limiting, WebSocket proxy (`/ws`) |
| `auth-service` | `8081` | User registration/login, RS256 JWT + JWKS issuance, Redis token revocation |
| `orchestrator-service` | `8082` | Workflow/task CRUD, Kahn's DAG validation, versioning, durable schedules, webhooks, HITL waits, transactional outbox, observability overview & trace correlation |
| `planning-service` | `8083` | Natural-language workflow plan generation (`NVIDIA_API_KEY`) |
| `execution-service` | `8084` | Kafka DAG runtime, task handlers (`NOOP`, `ECHO`, `TRANSFORM`, `SIMULATED`, `HTTP_CALL`, `HUMAN_WAIT`), priority ready-queue (`LOW`, `NORMAL`, `HIGH`, `CRITICAL`), leases/fencing, checkpoints, retries |
| `realtime-service` | `8085` | Authenticated STOMP/WebSocket broadcasting of workflow, task, and agent-handoff events |
| `memory-service` | `8086` | Tenant-isolated organizational memory store and retrieval |

> **Note:** `services/task-engine-service` and `services/observability-service` are retired empty placeholders; their responsibilities live in `orchestrator-service`, `execution-service`, and `monitoring/`.

---

## Repository Layout

```text
.
├── .env.example              # Environment template (copy to .env before running Compose)
├── docker-compose.yml        # Core stack (Postgres, Redis, Kafka, 7 backend services, frontend)
├── docs/                     # Architecture, API, DAG, security, and operational runbooks
├── frontend/                 # Next.js 16 + React 19 control plane
├── infra/
│   ├── kubernetes/           # Kubernetes manifests (validated via infra/scripts/validate-kubernetes.py)
│   └── scripts/
├── monitoring/               # Prometheus, Alertmanager, Grafana dashboards, Loki, Tempo, OTel Collector
├── scripts/ops/
│   ├── validate-env.ps1      # Windows environment validator
│   ├── validate-env.sh       # Linux/macOS environment validator
│   └── run-showcase-demo.ps1 # Deterministic end-to-end showcase smoke script
└── services/                 # Spring Boot 3.5 / Java 21 microservices
```

---

## Prerequisites

- **Docker Desktop** with Docker Compose v2
- **Java 21** (Maven wrapper `./mvnw` / `.\mvnw.cmd` is included per service)
- **Node.js 20+** and **npm 10+** (for local frontend checks/dev)
- **Python 3** (optional, for `infra/scripts/validate-kubernetes.py`)

---

## Quick Start (Docker Compose)

1. **Create and configure `.env`** from the template:
   ```powershell
   Copy-Item .env.example .env
   ```
   Fill in strong values for `POSTGRES_PASSWORD` / `SPRING_DATASOURCE_PASSWORD`, `POSTGRES_MONITOR_PASSWORD`, `GRAFANA_ADMIN_PASSWORD`, `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` (or `ORYNX_AUTH_JWT_PRIVATE_KEY_PATH` / `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true` for local dev), and `NVIDIA_API_KEY` (a non-placeholder string is sufficient unless invoking AI planning).

2. **Validate `.env`** (without printing secrets):
   - Windows (PowerShell):
     ```powershell
     .\scripts\ops\validate-env.ps1 -File .env -ObservabilityProfile
     ```
   - Linux/macOS:
     ```bash
     bash scripts/ops/validate-env.sh --file .env --profile observability
     ```

3. **Start the full platform + observability stack:**
   ```bash
   docker compose --profile observability up -d --build
   ```

4. **Verify health endpoints:**
   - Frontend UI: `http://localhost:3000/login` (`200`)
   - API Gateway Health: `http://localhost:8080/actuator/health` (`200`)
   - Grafana: `http://localhost:3001/api/health` (`200`)
   - Prometheus: `http://localhost:9090/-/healthy` (`200`)

---

## 5-Minute End-to-End Showcase Walkthrough

Run the deterministic showcase script (no external `NVIDIA_API_KEY` required):

```powershell
.\scripts\ops\run-showcase-demo.ps1
```

What it verifies end-to-end through `gateway-service` (`http://localhost:8080`):
1. Confirms `GET /actuator/health` returns `200` and unauthenticated `GET /api/v1/observability/overview` fails closed with `401`.
2. Registers an ephemeral demo user (`POST /api/v1/users/register`) and logs in (`POST /api/v1/users/login`) for an RS256 Bearer JWT.
3. Creates a 4-task diamond DAG (`NOOP` → `ECHO` + `TRANSFORM` → `NOOP`) via `POST /api/v1/workflows`, starts it (`PATCH /api/v1/workflows/{id}/start`), and polls until `COMPLETED`.
4. Confirms all 4 tasks reached `COMPLETED` (`GET /api/v1/workflows/{id}/tasks`) and lifecycle events were recorded (`GET /api/v1/timeline/{id}`).
5. Queries `GET /api/v1/observability/overview` with W3C `traceparent` propagation (`200`).

Then in the browser:
- Open `http://localhost:3000`, sign in, and inspect the completed workflow's **Task DAG** graph and **Timeline**.
- Open `http://localhost:3000/observability` for live service overview & trace correlation, and `http://localhost:3001` for Grafana dashboards.

---

## Verification Commands

- **Compose & Kubernetes validation:**
  ```bash
  docker compose config -q
  docker compose --profile observability config -q
  python infra/scripts/validate-kubernetes.py
  ```
- **Frontend:**
  ```bash
  cd frontend
  npm run typecheck
  npm test
  ```
- **Backend (CI-scoped unit & Testcontainers PostgreSQL suites — see [`.github/workflows/ci.yml`](.github/workflows/ci.yml)):**
  - `execution-service`: `./mvnw -B test "-Dtest=!ExecutionActuatorOverrideSecurityTest,!ExecutionServiceApplicationTests"` (with `JWT_SECRET` set)
  - `orchestrator-service`: `./mvnw -B test "-Dtest=!OrchestratorActuatorOverrideSecurityTest,!OrchestratorServiceApplicationTests,!DatabaseIndexAndPaginationSpringPostgreSqlTest,!WebSocketStompIntegrationTest,!WorkflowExecutionPausedConsumerUnitTest,!WorkflowExecutionPausedIntegrationTest,!OrchestratorKafkaIntegrationTest,!AnalyticsAndPerformanceAuthorizationPostgreSqlTest,!DistributedLockIntegrationTest,!WorkflowAdmissionIntegrationTest"` (with `JWT_SECRET` set)
  - Opt-in isolated Redis changed-IP recovery integration test (`orchestrator-service`, requires Docker):
    ```bash
    cd services/orchestrator-service
    ./mvnw -B verify -Predis-recovery-it -DskipUTs=true
    ```

For full endpoint references, architecture deep dives, environment setup, and runbooks, see the documentation index at [`docs/README.md`](docs/README.md), [`docs/API_ENDPOINTS.md`](docs/API_ENDPOINTS.md), [`docs/ENVIRONMENT_SETUP.md`](docs/ENVIRONMENT_SETUP.md), [`docs/ORYNX_ADMIN_BOOTSTRAP_CONFIGURATION.md`](docs/ORYNX_ADMIN_BOOTSTRAP_CONFIGURATION.md), [`docs/ORYNX_GOOGLE_OAUTH_CONFIGURATION.md`](docs/ORYNX_GOOGLE_OAUTH_CONFIGURATION.md), and [`ORYNX_AUTOMATION_INTEGRATION_ROADMAP.md`](ORYNX_AUTOMATION_INTEGRATION_ROADMAP.md).
