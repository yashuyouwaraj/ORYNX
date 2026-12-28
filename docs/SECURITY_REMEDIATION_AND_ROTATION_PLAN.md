# ORYNX Security Remediation, Credential Rotation & Git-History Cleanup Plan

> **Authorization Status:** `PREPARED — AWAITING EXPLICIT USER AUTHORIZATION`
> No live credential rotation, Git-history rewrite, or force-push has been executed.
> This document contains **zero secret values**.

---

## 1. Confirmed Exposure Inventory

| Credential | Current Working Tree | Git History (`origin`) | Current Runtime Risk |
|---|---|---|---|
| `REDIS_PASSWORD` / `SPRING_DATA_REDIS_PASSWORD` | Redacted in [FORM_TRIGGER_INVESTIGATION_REPORT.md](./archive/automation/FORM_TRIGGER_INVESTIGATION_REPORT.md) (`0` hits) | **EXPOSED** in 4 prior commits (`2afd6c0`, `98fe199`, `49e66de`, `c3b53ae`) + removal diff in `13af546` (`127` refs / `28` `origin` heads, `0` tags) | **HIGH** — active dev password remains valid until rotated |
| `POSTGRES_PASSWORD` / `SPRING_DATASOURCE_PASSWORD` / `SPRING_FLYWAY_PASSWORD` | Redacted (`0` hits) | **EXPOSED** in same 4 prior commits + removal diff in `13af546` | **HIGH** — active dev password remains valid until rotated |
| `POSTGRES_MONITOR_PASSWORD` | Local `.env` equals default monitor username (`orynx_monitor`) | Role/username references only in 4 tracked files (`docker-compose.yml`, `ENVIRONMENT_SETUP.md`, `OBSERVABILITY.md`, `ensure-monitoring-user.sh`) | **MEDIUM** — weak password; must rotate to CSPRNG secret |
| `GRAFANA_ADMIN_PASSWORD` | Length `5` in local `.env` | `0` hits | **LOW (local)** — replace before non-local use |

---

## 2. Redis Credential Rotation Plan

### Dependencies
- Server: `redis` (`REDISCLI_AUTH` → `redis-server --appendonly yes --requirepass`).
- Clients (7 services): `auth-service`, `gateway-service`, `orchestrator-service`, `execution-service`, `planning-service`, `memory-service`, `realtime-service` (`SPRING_DATA_REDIS_PASSWORD`).
- Optional exporter: `redis-exporter` (currently stopped).

### Safe Rotation Sequence
1. Verify host free RAM `>= 500 MB` and all core containers `healthy`.
2. Save off-repo backup of `.env` (restricted permissions; delete after verification).
3. Persist Redis state: `docker exec orynx-redis-1 redis-cli BGSAVE` (AOF already enabled).
4. Generate a 32-byte CSPRNG password directly into ignored `.env` for both `REDIS_PASSWORD` and `SPRING_DATA_REDIS_PASSWORD` (no console output, no command history).
5. Recreate Redis only: `docker compose up -d --no-deps redis` → poll until `healthy`.
6. Sequentially recreate dependent services (check RAM `>= 500 MB` before each):
   `auth-service` → `gateway-service` → `orchestrator-service` → `execution-service` → `planning-service` → `memory-service` → `realtime-service`.
7. Never run `docker compose down` or delete Redis volumes.

### Post-Rotation Validation
- `env -u REDISCLI_AUTH redis-cli PING` → `NOAUTH`.
- `env -u REDISCLI_AUTH redis-cli --no-auth-warning -a invalid PING` → `WRONGPASS`.
- `redis-cli PING` (container env `REDISCLI_AUTH`) → `PONG`.
- All 7 services report `/actuator/health/readiness=UP` with `0` Redis auth errors in logs.
- Redis revocation fail-closed (`ORYNX_AUTH_REVOCATION_REDIS_FAIL_CLOSED=true`, `ORYNX_JWT_REVOCATION_FAIL_CLOSED=true`) and admission control (`ORYNX_ADMISSION_FAILURE_POLICY=FAIL_CLOSED`) remain enabled.

### Rollback
Restore prior `.env` backup, run `docker compose up -d --no-deps redis`, and sequentially recreate the 7 dependent services.

---

## 3. PostgreSQL Credential Rotation Plan

### Dependencies
- Server: `postgres` (`pg_hba.conf`: `local/127.0.0.1/::1 trust`, `host all all all scram-sha-256`).
- Roles: `postgres` (superuser), `orynx_monitor` (least-privilege `pg_monitor`).
- Clients (5 services): `auth-service`, `orchestrator-service`, `execution-service`, `planning-service`, `memory-service`.
- Optional exporter: `postgres-exporter` (currently stopped).

### Safe Rotation Sequence
1. Verify host free RAM `>= 500 MB` and take a logical backup (`pg_dumpall`) stored outside the repository.
2. Save off-repo backup of `.env`.
3. Generate separate 32-byte CSPRNG passwords directly into ignored `.env` for:
   - `POSTGRES_PASSWORD`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_FLYWAY_PASSWORD` (matching value unless separate Flyway role is configured)
   - `POSTGRES_MONITOR_PASSWORD` (distinct value for `orynx_monitor`)
4. Update PostgreSQL roles via `psql` stdin (never CLI arguments or echoed output) while keeping the `postgres` container running (zero volume reset):
   - `ALTER USER postgres WITH PASSWORD :'new_pg_pass';`
   - `ALTER ROLE orynx_monitor WITH PASSWORD :'new_mon_pass';`
5. Sequentially recreate dependent services (check RAM `>= 500 MB` before each):
   `auth-service` → `orchestrator-service` → `execution-service` → `planning-service` → `memory-service`.
6. Update `postgres-exporter` when the `observability` profile is next enabled.

### Post-Rotation Validation
- Confirm new passwords authenticate over TCP `scram-sha-256` and old passwords are rejected.
- All 5 services report `/actuator/health/readiness=UP`.
- Prometheus `hikaricp_connections_timeout_total` remains `0`.
- Verify historical mission/workflow/execution rows remain unchanged (`missions.id=1`, `missions.id=6`, `workflows.id=21`, `workflow_executions.id IN (7,8,9,10,18)`).

### Rollback
Use local `trust` socket inside `orynx-postgres-1` to restore prior role passwords via `psql` stdin, restore `.env` backup, and sequentially recreate dependent services.

---

## 4. Git-History Cleanup Plan

> **Prerequisite:** Complete Sections 2 and 3 (live credential rotation) **before** rewriting Git history.
> **Remote:** `https://github.com/yashuyouwaraj/ORYNX.git` (`28` remote heads, `0` tags).
> **Tooling note:** `git-filter-repo` is not currently installed locally (`pip install git-filter-repo`).

1. Freeze pushes/PRs and pause CI workflows (`ci.yml`, `security.yml`).
2. Take a bare mirror backup outside the repository.
3. Install `git-filter-repo`.
4. Create an external `replacements.txt` outside the repo mapping each exposed literal to `<REDACTED_DEV_CREDENTIAL>`. Delete immediately after step 6.
5. Run `git filter-repo --replace-text <path-to-external-replacements.txt>` on a fresh mirror clone.
6. Verify zero matches across all refs without echoing values (`git log --all -S <old-secret>` returns empty for each secret).
7. Coordinated push: `git push --force-with-lease --all origin` (delete obsolete unmerged branches containing old commits if approved).
8. Notify collaborators and CI caches:
   - Fresh re-clone preferred, or `git fetch --all && git reset --hard origin/<branch>`.
   - Local cleanup: `git reflog expire --expire=now --all && git gc --prune=now --aggressive`.
9. Re-enable CI workflows and verify automated Gitleaks (`security.yml`) passes on `main`.
10. Delete temporary off-repo backup/replacement files securely once verified.

---

## 5. External Provider Status

- **Microsoft Graph / OneDrive:**
  - Status: `DEVELOPMENT`
  - Implementation: `PRESENT`
  - Live integration: `DEFERRED`
  - Reason: No Microsoft subscription or Entra application credentials are available.
