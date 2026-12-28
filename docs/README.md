# ORYNX Documentation Index

Central navigation for ORYNX architecture, APIs, environment setup, security, operations, and historical implementation archives.

---

## 1. Getting Started & Configuration

| Document | Purpose |
| --- | --- |
| [../README.md](../README.md) | Platform overview, architecture diagram, Docker quick start, and verification commands |
| [ENVIRONMENT_SETUP.md](./ENVIRONMENT_SETUP.md) | Full environment variable reference, local/staging configuration, and startup profiles |
| [../.env.staging.example](../.env.staging.example) | Secret-free staging variable inventory; placeholders are not deployable values |
| [ORYNX_ADMIN_BOOTSTRAP_CONFIGURATION.md](./ORYNX_ADMIN_BOOTSTRAP_CONFIGURATION.md) | Secure initial administrator bootstrap variables and reconciliation policy |
| [ORYNX_GOOGLE_OAUTH_CONFIGURATION.md](./ORYNX_GOOGLE_OAUTH_CONFIGURATION.md) | Google OAuth 2.0 client, state secret, and connector setup (Gmail, Sheets, Drive) |
| [../ORYNX_AUTOMATION_INTEGRATION_ROADMAP.md](../ORYNX_AUTOMATION_INTEGRATION_ROADMAP.md) | Authoritative Automation & Integration Platform roadmap (Phases 1–4) |

---

## 2. Architecture & Execution Engine

| Document | Purpose |
| --- | --- |
| [DAG_EXECUTION_ENGINE.md](./DAG_EXECUTION_ENGINE.md) | Distributed DAG runtime, task leasing, fencing tokens, and worker execution |
| [DAG_DATAFLOW_AND_BRANCHING.md](./DAG_DATAFLOW_AND_BRANCHING.md) | Conditional branching, data mapping, and flow-control node semantics |
| [TRANSACTIONAL_OUTBOX.md](./TRANSACTIONAL_OUTBOX.md) | Atomic PostgreSQL + Kafka outbox dispatch |
| [MULTI_INSTANCE_EXECUTION.md](./MULTI_INSTANCE_EXECUTION.md) | Horizontal execution scaling and multi-worker coordination |
| [REDIS_COORDINATION.md](./REDIS_COORDINATION.md) | Distributed locks, schedule claiming, and token revocation in Redis |
| [EXTERNAL_TASK_RUNTIME.md](./EXTERNAL_TASK_RUNTIME.md) | External task execution contracts and timeout/checkpoint behavior |
| [CAPABILITY_REGISTRY.md](./CAPABILITY_REGISTRY.md) | Supported task types and platform capabilities |
| [DATABASE_MIGRATIONS.md](./DATABASE_MIGRATIONS.md) | Flyway schema ownership and migration conventions |
| [MEMORY_SERVICE_CUTOVER.md](./MEMORY_SERVICE_CUTOVER.md) | `memory-service` architecture and cutover specification |
| [REALTIME_SERVICE_CUTOVER.md](./REALTIME_SERVICE_CUTOVER.md) | `realtime-service` STOMP/WebSocket architecture |

---

## 3. API & Security

| Document | Purpose |
| --- | --- |
| [API_ENDPOINTS.md](./API_ENDPOINTS.md) | REST and WebSocket API reference across gateway and backend services |
| [IDENTITY_AND_ACCESS_SECURITY.md](./IDENTITY_AND_ACCESS_SECURITY.md) | RS256 JWT authentication, JWKS, RBAC, and tenant isolation |
| [SECURITY_REMEDIATION_AND_ROTATION_PLAN.md](./SECURITY_REMEDIATION_AND_ROTATION_PLAN.md) | Redis/PostgreSQL credential rotation and Git-history cleanup plan (awaiting authorization) |

---

## 4. Observability, Resilience & Operations

| Document | Purpose |
| --- | --- |
| [OBSERVABILITY.md](./OBSERVABILITY.md) | OpenTelemetry, Prometheus, Grafana, Loki, and Tempo telemetry architecture |
| [DISTRIBUTED_OBSERVABILITY.md](./DISTRIBUTED_OBSERVABILITY.md) | W3C `traceparent` propagation, correlation IDs, and trace lookup |
| [ALERTING.md](./ALERTING.md) | Prometheus alerting rules and Alertmanager routing |
| [SLO.md](./SLO.md) | Service Level Objectives and error-budget definitions |
| [RESILIENCE_ENGINEERING.md](./RESILIENCE_ENGINEERING.md) | Fault tolerance, lease recovery, and chaos validation |
| [RETRY_RESILIENCE.md](./RETRY_RESILIENCE.md) | Exponential backoff and retry policy semantics |
| [PLATFORM_RELIABILITY_AND_DR.md](./PLATFORM_RELIABILITY_AND_DR.md) | Disaster recovery, PostgreSQL backup/restore, and DR drills |
| [PRODUCTION_READINESS_AND_OPERATIONS.md](./PRODUCTION_READINESS_AND_OPERATIONS.md) | Operational checklists and production readiness criteria |
| [runbooks/STAGING_DEPLOYMENT_CHECKLIST.md](./runbooks/STAGING_DEPLOYMENT_CHECKLIST.md) | Operator-owned configuration and controlled staging release checklist |
| [MEMORY_SERVICE_STAGING_VALIDATION_RUNBOOK.md](./MEMORY_SERVICE_STAGING_VALIDATION_RUNBOOK.md) | Staging validation runbook for `memory-service` |
| [runbooks/](./runbooks/) | Incident response runbooks (Kafka, PostgreSQL, Redis, SLO burn, Outbox, Workers) |

---

## 5. Historical Archive (`docs/archive/`)

Completed milestone, phase, step, UI redesign, and validation reports are preserved for engineering context:

- [`docs/archive/authentication/`](./archive/authentication/) — Admin bootstrap, RBAC navigation, and identity reports
- [`docs/archive/automation/`](./archive/automation/) — Phase 1–3 trigger, DAG, scheduling, HITL, and milestone reports
- [`docs/archive/frontend-ui/`](./archive/frontend-ui/) — React Bits UI redesign, GlassSurface header, Holo Mosaic, auth particles, and favicon reports
- [`docs/archive/infrastructure/`](./archive/infrastructure/) — Kubernetes, observability discovery, and staging reports
- [`docs/archive/integrations/`](./archive/integrations/) — M2A–M2C GitHub connector implementation reports
- [`docs/archive/testing/`](./archive/testing/) — Integrated runtime and local staging validation reports
