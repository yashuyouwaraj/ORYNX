# OrynX Platform Reliability, CI/CD & Disaster Recovery Architecture (Step 37)

## 1. CI/CD Pipeline Architecture
Implemented in [ci.yml](../.github/workflows/ci.yml):
- **Triggers**: Push & PR to `main`, `feature/workflow-monitoring`, `feat/**`, `fix/**`, plus `workflow_dispatch`.
- **Least Privilege**: Top-level `permissions: contents: read`; per-job `timeout-minutes`; `concurrency` cancellation on superseded pushes.
- **Jobs**:
  1. `config-and-compose`: Validates `.env.example` (`validate-env.sh --template`) and `docker compose config -q` (base + `docker-compose.multi-execution.yml`).
  2. `backend-auth`, `backend-gateway`, `backend-planning`, `backend-execution`, `backend-orchestrator`: Java 21 (Temurin), Maven cache, Surefire XML artifact retention (14 days), PostgreSQL 17 Testcontainers execution.
  3. `frontend`: Node 22, deterministic `npm ci`, `npm run lint`, `npm run typecheck`, `npm test` (14 native Node tests), `npm run build`.
  4. `dr-backup-restore-drill`: Executes `scripts/dr/dr-drill.sh` against ephemeral PostgreSQL 17 containers.
  5. `container-builds`: Matrix build validation (`push: false`) for all 6 service Dockerfiles with Buildx GHA caching.

### Recommended Branch Protection Settings (`feature/workflow-monitoring` & `main`)
- Require pull request with at least 1 approving review before merging.
- Require status checks to pass: `config-and-compose`, all 5 `backend-*` jobs, `frontend`, `dr-backup-restore-drill`, `secret-scan`, `trivy-fs-and-config`.
- Disable direct pushes, force pushes, and branch deletion.
- Prefer strict fast-forward or squash/linear history according to release policy.

## 2. Security & Supply-Chain Scanning
Implemented in [security.yml](../.github/workflows/security.yml):
- **Secret Detection**: Gitleaks (`gitleaks/gitleaks-action@v2`) on full Git history.
- **Dependency, Lockfile & IaC Scanning**: Trivy (`aquasecurity/trivy-action@0.28.0`) scanning Maven POMs, `package-lock.json`, and Dockerfiles with severity threshold `CRITICAL,HIGH`, `ignore-unfixed: true`, and SARIF upload.
- **Frontend Audit**: `npm audit --omit=dev --audit-level=high`.
- **Static Analysis (SAST)**: GitHub CodeQL for `java-kotlin` and `javascript-typescript` on PRs, pushes, and weekly Monday 04:00 UTC schedule.
- **Detected vs. Verified Exploitable Policy**: Automated scanners report *candidate* CVEs/misconfigurations. Each `CRITICAL`/`HIGH` finding must be triaged for reachability and exploitability in OrynX's runtime path before marking as accepted/suppressed (with expiry date and rationale in `.trivyignore`) or patched (SLA: `CRITICAL` <= 48h, `HIGH` <= 7d).
- **PR Secret Isolation**: Neither `ci.yml` nor `security.yml` exposes production credentials to PR workflows; placeholder test values are scoped strictly to unit/compose validation steps.

## 3. Reproducible Container Builds
- All 5 Java services use pinned multi-stage `maven:3.9.9-eclipse-temurin-21-alpine` -> `eclipse-temurin:21-jre-alpine`, non-root `orynx:orynx`, SHA-256 verified OpenTelemetry Java agent (`2.11.0`), and `/actuator/health/readiness` `HEALTHCHECK`.
- `frontend/Dockerfile` uses `node:22-alpine` with `npm ci`, Next.js standalone output, and non-root `nextjs`.
- Step 37 adds `.dockerignore` to `auth-service`, `gateway-service`, `orchestrator-service`, and `execution-service` to exclude `target/`, `.idea/`, `.git/`, and `.env*` from Docker build contexts.

## 4. PostgreSQL Backup, Verification, Retention & Safe Restore
Implemented in `scripts/dr/` (both Bash `.sh` and PowerShell `.ps1`):
- **`pg-backup`**: Consistent `pg_dump -Fc --no-owner --no-privileges` -> timestamped `.dump`, `.sha256`, and `.manifest.json` (zero credentials stored).
- **`pg-verify`**: Validates `.sha256`, `.manifest.json`, and `pg_restore --list` archive TOC without touching any DB.
- **`pg-restore`**: Safe-by-default — refuses execution without `--confirm-destructive` / `-ConfirmDestructive`, refuses restoring into primary DB `orynx` without explicit `--allow-primary-db` / `-AllowPrimaryDb`, and always verifies checksum before restoring.
- **`pg-retention`**: Prunes backups older than `14` days while always preserving at least `7` most recent backups (`--dry-run` supported).
- **`dr-drill`**: Automated isolated PostgreSQL 17 backup -> verify -> tamper-rejection -> safe restore -> schema/fixture verification drill.

### RPO / RTO Targets vs. Measured Drill Outcomes
| Metric | Proposed Operational Target | Measured Isolated Drill Result (Step 37) |
|---|---|---|
| **RPO** (Recovery Point Objective) | `<= 15 minutes` (with scheduled periodic dumps) or `<= 1 minute` (with future WAL archiving / PITR) | Snapshot-based (`pg_dump`); continuous WAL archiving not yet enabled |
| **RTO** (Recovery Time Objective — DB restore) | `<= 15 minutes` for full platform recovery | Measured in isolated PostgreSQL 17 drill (see Step 37 report; sub-5s for baseline schema + fixtures) |

## 5. Distributed Platform Recovery Summary
| Failure Component | Existing OrynX Recovery Mechanism | Operator Runbook |
|---|---|---|
| **PostgreSQL** | Transactional outboxes + Flyway schema invariants + `scripts/dr/pg-restore` | [DisasterRecoveryAndBackup.md](runbooks/DisasterRecoveryAndBackup.md) |
| **Kafka** | Transactional outbox relay (`orchestrator` & `execution`) buffers events in PostgreSQL until broker recovers; DLT inspection/replay via Step 34 admin control plane | [KafkaUnavailable.md](runbooks/KafkaUnavailable.md), [OutboxDeadLetterAndLag.md](runbooks/OutboxDeadLetterAndLag.md) |
| **Execution Worker** | Lease heartbeat + generation fencing + stale-task recovery scanner + multi-instance Kafka rebalance (Step 35) | [WorkerFailureAndRecovery.md](runbooks/WorkerFailureAndRecovery.md), [MultiInstanceExecutionPlane.md](runbooks/MultiInstanceExecutionPlane.md) |
| **Redis** | Fail-closed admission control + reconciliation (`ORYNX_ADMISSION_FAILURE_POLICY=FAIL_CLOSED`) | [RedisUnavailable.md](runbooks/RedisUnavailable.md) |

## 6. Test Exclusion Catalog (22 Pre-Existing Exclusions)
| Service | Excluded Tests | Category | Reason |
|---|---|---|---|
| `auth-service` (4) | `AuthServiceApplicationTests`, `ActuatorSecurityTest`, `AuthActuatorOverrideSecurityTest`, `AuthDatabaseIndexMigrationPostgreSqlTest` | External Infrastructure Dependency | Require live local PostgreSQL/Kafka on `localhost:5432`/`29092` and `JWT_SECRET` rather than Testcontainers |
| `execution-service` (3) | `ExecutionCoordinationPostgreSqlTest`, `ExecutionActuatorOverrideSecurityTest`, `ExecutionServiceApplicationTests` | External Infrastructure Dependency | Require live local PostgreSQL/Redis/Kafka endpoints |
| `orchestrator-service` (15) | `OrchestratorActuatorOverrideSecurityTest`, `OrchestratorServiceApplicationTests`, `DatabaseIndexAndPaginationSpringPostgreSqlTest`, `WebSocketStompIntegrationTest`, `WorkflowExecutionPausedConsumerUnitTest`, `WorkflowExecutionPausedIntegrationTest`, `OrchestratorKafkaIntegrationTest`, `AnalyticsAndPerformanceAuthorizationPostgreSqlTest`, `DatabaseIndexAndPaginationPostgreSqlTest`, `WorkflowOwnershipMigrationPostgreSqlTest`, `WorkflowStatusConstraintMigrationPostgreSqlTest`, `DistributedLockIntegrationTest`, `WorkflowAdmissionIntegrationTest`, `WorkflowLifecyclePostgreSqlTest`, `WorkflowSchedulerPostgreSqlTest` | External Infrastructure / Live Broker & Redis Dependency | Require live PostgreSQL/Redis/Kafka infrastructure or Spring context wired to `localhost` services |
| `planning-service` (0) | None (restored in Step 37 CI with `NVIDIA_API_KEY` placeholder) | **Restored** | All 29/29 tests now pass cleanly in CI |
| `gateway-service` (0) | None | Fully Verified | 111/111 tests pass cleanly |
| `frontend` (0) | None (restored in Step 37 CI) | **Restored** | `lint`, `typecheck`, 14/14 `npm test`, and `npm run build` all pass cleanly |
