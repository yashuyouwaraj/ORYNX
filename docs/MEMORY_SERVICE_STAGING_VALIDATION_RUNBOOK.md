# OrynX Memory Service — Staging Validation Runbook & Owner Checklist

- **Repository baseline:** `main` / `origin/main` at the approved staging-release SHA (clean working tree; incorporates baseline `81c09e64ddfa96e1fcd8700162c677bd8c69d7c5` and this runbook/dry-run update).
- **Status:** Operational runbook for review. Local rehearsal results (`step67` local E2E and `57/57` local orchestrator test runs) do **not** establish staging readiness.
- **Excluded (separately approved future actions — no commands included here):** staging/production Kubernetes deployment (`kubectl apply`), migration `--apply` / `-Apply`, enabling `ORYNX_MEMORY_SERVICE_ENABLED=true`, switching gateway `MEMORY_SERVICE_URL` to `memory-service:8086`, and production cutover.

---

## Gate 1 — Access, Isolation & Backup Verification *(Strictly Read-Only)*

**Prerequisites:**
- Isolated non-production staging Kubernetes context (`<STAGING_CONTEXT>`) and namespace (`<STAGING_NAMESPACE>`) configured out-of-band (**exact names: to confirm**).
- Isolated non-production staging PostgreSQL 17 endpoint (`<STAGING_PG_HOST>`, `<STAGING_PG_PORT>`, `<STAGING_PG_DB>`, `<STAGING_PG_USER>`) and `psql` access (host or staging bastion; **auth method `.pgpass`/IAM and bastion path: to confirm**).
- Provider-level restorable staging DB snapshot/backup created prior to validation (**backup tool, snapshot ID, and restore-drill evidence: to confirm**).

**Commands (read-only):**
```bash
# 1. Confirm clean repository baseline
git fetch origin
git rev-parse --abbrev-ref HEAD main origin/main
git status --short

# 2. Confirm staging Kubernetes context & read-only RBAC (covers all Gate 2 resources)
kubectl config get-contexts
for res in deployments pods services endpoints horizontalpodautoscalers ingresses networkpolicies configmaps secrets; do
  printf "%s: " "$res"
  kubectl --context=<STAGING_CONTEXT> auth can-i get "$res" -n <STAGING_NAMESPACE>
done

# 3. Confirm non-production staging DB identity (no credentials printed)
psql -h <STAGING_PG_HOST> -p <STAGING_PG_PORT> -U <STAGING_PG_USER> -d <STAGING_PG_DB> \
  -At -c "SELECT current_database(), current_user, inet_server_addr(), version();"
```
- Plus provider read-only backup status command (**provider-specific command: to confirm**).

**Expected results:**
- `main` and `origin/main` match the approved staging-release SHA; `git status --short` is empty.
- All `kubectl auth can-i` checks return `yes` against the confirmed non-production `<STAGING_CONTEXT>` / `<STAGING_NAMESPACE>`.
- PostgreSQL returns PostgreSQL 17 and the positively identified non-production `<STAGING_PG_DB>`.
- Staging backup/snapshot status is `available`/`completed` with a confirmed restore path (**to confirm**).

**Evidence to record:** Commit hash, `<STAGING_CONTEXT>`, `<STAGING_NAMESPACE>`, non-sensitive DB host/name/version, backup snapshot ID/timestamp, and isolation confirmation (no secrets).

**Stop conditions:** Unexpected commit or dirty tree; ambiguous/shared/production cluster or DB; missing `kubectl`/`psql` access; unverified or missing restorable backup.

---

## Gate 2 — Read-Only Configuration & Deployment Inspection *(Strictly Read-Only)*

**Supporting repository sources:** `infra/kubernetes/30-services/memory-service.yaml`, `infra/kubernetes/10-configmaps.yaml`, `infra/kubernetes/15-secrets.template.yaml`, `infra/kubernetes/40-ingress.yaml`, `infra/kubernetes/50-hpa.yaml`, `infra/kubernetes/60-network-policies.yaml`, `infra/scripts/validate-kubernetes.py`.

**Commands (read-only):**
```bash
# 1. Re-verify static repository manifests
python infra/scripts/validate-kubernetes.py

# 2. Inspect deployed workloads, services, endpoints, HPA, Ingress, and NetworkPolicies
kubectl --context=<STAGING_CONTEXT> get deploy,pods,svc,endpoints,hpa,ingress,netpol -n <STAGING_NAMESPACE>

# 3. Verify pre-cutover ConfigMap invariants (non-sensitive keys)
kubectl --context=<STAGING_CONTEXT> get configmap orchestrator-service-config -n <STAGING_NAMESPACE> \
  -o jsonpath='{.data.ORYNX_MEMORY_SERVICE_ENABLED} {.data.ORYNX_MEMORY_SERVICE_FAIL_OPEN}{"\n"}'
kubectl --context=<STAGING_CONTEXT> get configmap gateway-service-config -n <STAGING_NAMESPACE> \
  -o jsonpath='{.data.MEMORY_SERVICE_URL}{"\n"}'
kubectl --context=<STAGING_CONTEXT> get configmap orynx-common-config -n <STAGING_NAMESPACE> \
  -o jsonpath='{.data.ORYNX_OBSERVABILITY_METRICS_ENABLED} {.data.ORYNX_OBSERVABILITY_METRICS_PORT}{"\n"}'

# 4. Verify required Secret key names ONLY (NEVER print secret values)
kubectl --context=<STAGING_CONTEXT> get secret \
  orynx-db-secret auth-service-secret orchestrator-service-secret memory-service-secret \
  -n <STAGING_NAMESPACE> \
  -o jsonpath='{range .items[*]}{.metadata.name}: {range $k,$v := .data}{$k} {end}{"\n"}{end}'
```

**Deployment status branching:**
- **Path A (`memory-service` already deployed in `<STAGING_NAMESPACE>`):** Verify `memory-service` and dependent workloads (`postgres`, `redis`, `kafka`, `auth-service`, `planning-service`, `orchestrator-service`, `execution-service`, `gateway-service`) are `Running` and `Ready`, then continue to Gate 3.
- **Path B (`memory-service` not yet deployed in `<STAGING_NAMESPACE>`):** **STOP here.** Staging deployment requires separate explicit approval before continuing to Gates 3–5.

**Expected results (Path A):**
- `validate-kubernetes.py` passes (`55 resources validated`).
- `orchestrator-service-config`: `ORYNX_MEMORY_SERVICE_ENABLED=false`, `ORYNX_MEMORY_SERVICE_FAIL_OPEN=false`.
- `gateway-service-config`: `MEMORY_SERVICE_URL` targets `orchestrator-service:8082` (repo default uses namespace `orynx`: `http://orchestrator-service.orynx.svc.cluster.local:8082`; if `<STAGING_NAMESPACE>` differs, exact DNS name is **to confirm**).
- `orynx-common-config`: `ORYNX_OBSERVABILITY_METRICS_ENABLED=true`, `ORYNX_OBSERVABILITY_METRICS_PORT=9100`.
- All four Secrets exist with expected key names (including `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` in both `orchestrator-service-secret` and `memory-service-secret`; **out-of-band value parity between those two secrets and any additional staging secret names: to confirm**).
- `orynx-edge-ingress` exposes only `/api`, `/ws` -> `gateway-service` and `/` -> `frontend` (port `9100` and `memory-service` are not exposed).
- `auth-service-netpol` permits ingress on TCP `8081` from `memory-service`; `memory-service-netpol` permits ingress on TCP `8086` only from `gateway-service` and `orchestrator-service`, and egress to `postgres:5432`, `redis:6379`, `auth-service:8081`, `orchestrator-service:8082`.

**Evidence to record:** Deployment path (`A` or `B`), pod/probe status, pre-cutover ConfigMap values, Secret key-name inventory, out-of-band token-parity confirmation, Ingress/NetworkPolicy confirmation.

**Stop conditions:** Path B without separate deployment approval; CrashLooping/unready pods; `ORYNX_MEMORY_SERVICE_ENABLED=true` or gateway already routed to `memory-service:8086` (split-brain risk); missing Secret keys or unconfirmed token parity; missing `auth-service-netpol` rule; port `9100` exposed on Ingress.

---

## Gate 3 — Migration Dry-Run & Source/Target Reconciliation *(Strictly Read-Only)*

*(Must execute **before** any Gate 5 mutating E2E test so synthetic E2E memory rows do not skew staging row counts.)*

**Supporting repository sources:** `scripts/migration/backfill-memory-service.sh`, `scripts/migration/backfill-memory-service.ps1`, `scripts/migration/backfill-memory-service.sql`, `services/memory-service/src/main/resources/db/migration/V1__create_memory_service_entries.sql`.

**Commands (read-only; `--dry-run` ONLY — never `--apply`):**
```bash
# 1. Record row counts before dry-run
psql -h <STAGING_PG_HOST> -p <STAGING_PG_PORT> -U <STAGING_PG_USER> -d <STAGING_PG_DB> \
  -At -c "SELECT (SELECT COUNT(*) FROM organizational_memory_entries), (SELECT COUNT(*) FROM memory_service_entries);"

# 2. Run dry-run (Bash; PowerShell equivalent: .\scripts\migration\backfill-memory-service.ps1)
#    Reports source total/valid/invalid_skipped, target existing, pending, mismatched_rows, and id_conflicts.
PGHOST=<STAGING_PG_HOST> PGPORT=<STAGING_PG_PORT> PGDATABASE=<STAGING_PG_DB> PGUSER=<STAGING_PG_USER> \
  ./scripts/migration/backfill-memory-service.sh --dry-run

# 3. Confirm row counts unchanged after dry-run
psql -h <STAGING_PG_HOST> -p <STAGING_PG_PORT> -U <STAGING_PG_USER> -d <STAGING_PG_DB> \
  -At -c "SELECT (SELECT COUNT(*) FROM organizational_memory_entries), (SELECT COUNT(*) FROM memory_service_entries);"
```
*(If running raw SQL instead of `.sh`/`.ps1` when target rows exist, execute Query 4 of `scripts/migration/backfill-memory-service.sql` read-only.)*

**Expected results:**
- Script exits `0` with `Dry-run complete. Pending rows to backfill: <N>, mismatched_rows=0, id_conflicts=0. No rows written.`
- Pre- and post-dry-run counts match on both tables.
- `invalid_skipped=0`, `mismatched_rows=0`, and `id_conflicts=0`.

**Evidence to record:** Pre/post counts, `total`, `valid`, `invalid_skipped`, `existing`, `pending`, `mismatched_rows`, `id_conflicts` (no user payload data).

**Stop conditions:** Missing `memory_service_entries` table; any count delta before/after dry-run; non-zero `invalid_skipped`, `mismatched_rows`, or `id_conflicts` without an approved remediation plan.

---

## Gate 4 — Gateway Authorization & Internal-Path Protection *(Strictly Read-Only)*

**Supporting repository sources:** `services/gateway-service/src/main/java/com/orynx/gateway/filter/JwtAuthenticationFilter.java`, `services/gateway-service/src/main/resources/application.properties`, `services/gateway-service/src/test/java/com/orynx/gateway/filter/GatewayInternalRouteBlockingTest.java`.

**Commands (read-only `GET` probes using `curl --path-as-is`):**
```bash
for p in \
  "/api/v1/memory/internal/snapshots" \
  "/api/v1/internal/ownership/workflows/1" \
  "/api/v1/memory/%69nternal/snapshots" \
  "/api/v1/memory/./internal/snapshots" \
  "/api/v1/memory;x=1/internal/snapshots"; do
  printf "%s -> HTTP " "$p"
  curl --path-as-is -sS -o /dev/null -w "%{http_code}\n" \
    -H "X-Service-Auth: spoofed" -H "Authorization: Bearer invalid" \
    "<STAGING_GATEWAY_URL>${p}"
done

# Non-internal memory endpoint must require JWT auth (401, not 404 or 200)
curl --path-as-is -sS -o /dev/null -w "/api/v1/memory -> HTTP %{http_code}\n" \
  "<STAGING_GATEWAY_URL>/api/v1/memory"
```

**Expected results:**
- All 5 internal/encoded/dot-segment/matrix-parameter paths return `HTTP 404` at the gateway edge (`--path-as-is` ensures `curl` does not normalize `/./` client-side).
- Unauthenticated `GET /api/v1/memory` returns `HTTP 401`.

**Evidence to record:** Exact HTTP status code for all 6 probes.

**Stop conditions:** Any internal path returns anything other than `404`, or unauthenticated `/api/v1/memory` does not return `401`.

---

## Gate 5 — Health, Metrics, E2E & External-Infrastructure Tests

### Part 5A — Health & Prometheus Checks *(Strictly Read-Only)*

**Supporting repository sources:** `infra/kubernetes/30-services/memory-service.yaml`, `services/memory-service/src/main/java/com/orynx/memory/security/MemoryAuthFilter.java`, `services/memory-service/src/main/java/com/orynx/memory/config/PrometheusMetricsServer.java`, `monitoring/prometheus/prometheus.yml`, `monitoring/prometheus/prometheus.multi-execution.yml`.

**Commands (read-only):**
```bash
# 1. Read-only pod readiness & probe status (does NOT require pods/exec)
kubectl --context=<STAGING_CONTEXT> get pods -l app.kubernetes.io/name=memory-service -n <STAGING_NAMESPACE> -o wide
kubectl --context=<STAGING_CONTEXT> describe pods -l app.kubernetes.io/name=memory-service -n <STAGING_NAMESPACE>
# (Direct in-pod wget probe of http://127.0.0.1:8086/actuator/health/readiness requires
#  separately confirmed `create pods/exec` permission — to confirm.)

# 2. Validate repository Prometheus configs via disposable container with rules mounted
docker run --rm --entrypoint promtool \
  -v "$(pwd)/monitoring/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
  -v "$(pwd)/monitoring/prometheus/rules:/etc/prometheus/rules:ro" \
  prom/prometheus:v2.55.1 check config /etc/prometheus/prometheus.yml

docker run --rm --entrypoint promtool \
  -v "$(pwd)/monitoring/prometheus/prometheus.multi-execution.yml:/etc/prometheus/prometheus.multi-execution.yml:ro" \
  -v "$(pwd)/monitoring/prometheus/rules:/etc/prometheus/rules:ro" \
  prom/prometheus:v2.55.1 check config /etc/prometheus/prometheus.multi-execution.yml

# 3. Inspect live staging Prometheus scrape target for memory-service
# Note: in Kubernetes staging, scrape discovery (ServiceMonitor/PodMonitor vs static config)
# and exact `instance` label (`memory-service:9100` vs `<pod-ip>:9100`) are TO CONFIRM.
curl -sS "<STAGING_PROMETHEUS_URL>/api/v1/targets" | python -c "
import sys, json
targets = json.load(sys.stdin)['data']['activeTargets']
matches = [t for t in targets if 'memory-service' in json.dumps(t.get('labels', {})) or t.get('labels', {}).get('instance') == 'memory-service:9100']
print(json.dumps(matches, indent=2))
"
```

**Expected results:**
- All `memory-service` pods report `Ready` (`1/1`) with zero probe failure events.
- `promtool check config` succeeds on both configs (including `alert-rules.yml` and `slo-recording-rules.yml`).
- Staging Prometheus reports active `memory-service` target with `health: "up"` and `lastError: ""`.

**Stop conditions:** Unready pods or probe failures; `promtool` syntax/rule errors; missing or `down` `memory-service` Prometheus target.

### Part 5B — Step 67 Cross-Service E2E *(MUTATING — Separate Approval Required)*

**Supporting repository source:** `scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs`.

- **Persistent side effects (verified from source):** `after()` (`L217-L225`) only calls `/api/v1/users/logout` and closes WebSockets (`L446-L450`). It persists 2 registered users (`L172`), 2 agents (`e2e-researcher`, `e2e-reviewer` at `L313`), 1 workflow + execution + durable handoff message (`L322`, `L383`), and **2 `organizational_memory_entries` rows** (`L262`, `L353`).
- **Required before running:**
  1. Explicit written approval to write synthetic test records into `<STAGING_NAMESPACE>` / `<STAGING_PG_DB>`.
  2. Gate 3 dry-run already completed and recorded.
  3. Confirmed staging cleanup or DB-refresh mechanism for synthetic E2E records (**to confirm**).
- **Stop condition before execution:** If staging data mutation or cleanup is not explicitly approved, **do not run** this command; mark Gate 5B **Blocked**.

```bash
ORYNX_E2E_GATEWAY_URL="<STAGING_GATEWAY_URL>" \
  node --test scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs
```

### Part 5C — 10 CI-Excluded External-Infrastructure Orchestrator Tests *(MUTATING — Prohibited Against Shared Staging)*

**Supporting repository sources:** `.github/workflows/ci.yml`, `services/orchestrator-service/src/main/resources/application.properties`, `DistributedLockIntegrationTest.java`, `AnalyticsAndPerformanceAuthorizationPostgreSqlTest.java`, `OrchestratorKafkaIntegrationTest.java`.

- **Verified mutation hazards:** 6 of the 10 classes persist unrolled-back DB rows, delete Redis keys (`localhost:6379`), or publish poison JSON / pause events to Kafka topics (`localhost:29092`); `AnalyticsAndPerformanceAuthorizationPostgreSqlTest` executes `deleteAll()` on 4 workflow tables (`L90-L93`).
- **Strict prohibition:** **NEVER** run these 10 classes against shared staging PostgreSQL, Redis, or Kafka.
- **Permitted options (decision: to confirm):**
  - **Option 1 (Dedicated disposable staging test stack):** Provision dedicated disposable PostgreSQL + Redis (`localhost:6379`) + Kafka (`localhost:29092`), obtain explicit approval, run with `-Duser.timezone=UTC`, `-DargLine=-Duser.timezone=UTC`, and process-scoped `ORYNX_JWT_LEGACY_HS256_ENABLED=true`, and destroy only those disposable test dependencies afterward.
  - **Option 2 (Documented waiver):** Formally record acceptance of the isolated local `57/57` pass on `81c09e64ddfa96e1fcd8700162c677bd8c69d7c5` rather than mutating staging infrastructure.

---

## Gate 6 — Final Evidence Review & Cutover Decision *(Strictly Read-Only)*

**Supporting repository source:** `docs/MEMORY_SERVICE_CUTOVER.md`.

**Checklist:**
1. Gates 1–4 and Gate 5A passed with recorded non-sensitive evidence.
2. Gate 5B (Step 67 E2E) passed (with approved cleanup), and Gate 5C has either a passing dedicated-stack run or a documented waiver.
3. Rollback procedure is confirmed (`ORYNX_MEMORY_SERVICE_ENABLED=false` + `MEMORY_SERVICE_URL` back to `orchestrator-service:8082`, leaving `organizational_memory_entries` intact — `docs/MEMORY_SERVICE_CUTOVER.md`; **staging rollback drill & restore-drill evidence: to confirm**).
4. Operational readiness items verified: staging alert delivery/on-call routing (**to confirm**) and maintenance/write-freeze window requirement for any future `--apply` (**to confirm**).

**Decision:**
- Any required gate failed, blocked, or unverified -> **Not ready for cutover**.
- All gates verified -> **Staging validation complete; awaiting separate explicit authorization for cutover actions**.

---

## Staging-Scoped Cleanup Plan

- **Read-only sessions (Gates 1–4, 5A):** Close any temporary `kubectl port-forward` or bastion sessions opened during inspection.
- **Mutating test artifacts (Gate 5B, if approved and run):** Follow the staging owner's confirmed mechanism (e.g., staging DB refresh/restore from the Gate 1 snapshot or owner-approved scoped removal of synthetic E2E records — **exact procedure: to confirm**). Do **not** run broad table deletes or touch production.
- **Disposable test dependencies (Gate 5C Option 1, if used):** Tear down only the dedicated disposable test DB/Redis/Kafka provisioned for Gate 5C.

---

## Owner Confirmation Tracker

*(Do not paste secrets, passwords, tokens, or full connection strings.)*

| # | Owner Group & Item | Exact Question / Evidence Request | Owner Response | Status | Runbook Gate | Blocks |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | **Kubernetes / Platform** — Staging context & namespace | Provide non-production `<STAGING_CONTEXT>` and `<STAGING_NAMESPACE>`, confirm production isolation, and confirm out-of-band read-only `kubectl` access (`get` on `deployments`, `pods`, `services`, `endpoints`, `horizontalpodautoscalers`, `ingresses`, `networkpolicies`, `configmaps`, `secrets`). | | `Unconfirmed` | Gate 1, Gate 2, Gate 5A | Read-only validation |
| 2 | **Kubernetes / Platform** — Deployment status (Path A vs Path B) | Confirm whether `memory-service` is already deployed in `<STAGING_NAMESPACE>` (Path A) or requires a separately approved staging deploy (Path B); if `<STAGING_NAMESPACE>` ≠ `orynx`, confirm expected `orchestrator-service` DNS name. | | `Unconfirmed` | Gate 2 | Read-only validation (stops at Gate 2 if Path B) |
| 3 | **Kubernetes / Platform** — Staging Gateway endpoint | Provide reachable isolated `<STAGING_GATEWAY_URL>` for read-only edge probes (and later Step 67 E2E if approved). | | `Unconfirmed` | Gate 4, Gate 5B | Read-only validation |
| 4 | **Kubernetes / Platform** — Optional `pods/exec` RBAC | Confirm whether `create pods/exec` is granted for direct in-pod readiness checks, or if Gate 5A will rely solely on read-only `kubectl get/describe pods`. | | `Unconfirmed` | Gate 5A | Optional (does not block read-only validation) |
| 5 | **Database** — Isolated staging PostgreSQL 17 & `psql` access | Provide non-sensitive `<STAGING_PG_HOST>`, `<STAGING_PG_PORT>`, `<STAGING_PG_DB>`, `<STAGING_PG_USER>`, confirm isolation from production, and confirm `psql` access path (host or bastion + non-interactive auth method). | | `Unconfirmed` | Gate 1, Gate 3 | Read-only validation |
| 6 | **Database** — Restorable backup/snapshot evidence | Provide non-sensitive staging DB snapshot/backup ID, timestamp, `available`/`completed` status, provider verification command, and restore-drill/restorability evidence. | | `Unconfirmed` | Gate 1, Gate 6 | Read-only validation & Cutover |
| 7 | **Secrets / Security** — Secret presence & token parity | Confirm `orynx-db-secret`, `auth-service-secret`, `orchestrator-service-secret`, and `memory-service-secret` (plus any extra staging secrets) exist in `<STAGING_NAMESPACE>`, and confirm out-of-band that `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` matches between `orchestrator-service-secret` and `memory-service-secret` (no values). | | `Unconfirmed` | Gate 2 | Read-only validation |
| 8 | **Observability** — Staging Prometheus endpoint & scrape label | Provide reachable `<STAGING_PROMETHEUS_URL>`, confirm scrape discovery (`ServiceMonitor`/`PodMonitor` vs static config), and confirm expected target label (`memory-service:9100` vs `<pod-ip>:9100`). | | `Unconfirmed` | Gate 5A | Read-only validation |
| 9 | **Observability** — Staging alert delivery | Confirm staging alert routing/on-call delivery is verified for `memory-service` targets. | | `Unconfirmed` | Gate 6 | Cutover |
| 10 | **Release / Operations** — Step 67 E2E mutation approval & cleanup | Provide explicit written approval to create persistent synthetic records in staging (`2` users, `2` agents, `1` workflow/execution/handoff, `2` `organizational_memory_entries` rows) **and** confirm the approved staging cleanup/DB-refresh procedure. | | `Unconfirmed` | Gate 5B | Mutating test (Step 67 E2E) & Cutover |
| 11 | **Release / Operations** — 10 external-infra orchestrator tests disposition | Choose and record: **(Option 1)** provide dedicated, disposable staging test PostgreSQL + Redis + Kafka and approval to run them there (never against shared staging dependencies), **or (Option 2)** record a formal waiver accepting the isolated local `57/57` pass on `81c09e64ddfa96e1fcd8700162c677bd8c69d7c5`. | | `Unconfirmed` | Gate 5C | Mutating test (10-class suite) & Cutover |
| 12 | **Release / Operations** — Rollback drill & maintenance/write-freeze window | Confirm staging rollback-drill expectations (`ORYNX_MEMORY_SERVICE_ENABLED=false` + `MEMORY_SERVICE_URL` -> `orchestrator-service:8082`) and whether a maintenance/write-freeze window is required for any future separately approved migration `--apply`. | | `Unconfirmed` | Gate 6 | Cutover |

### Go / No-Go Rule & Separate Approvals
- **GO for read-only validation (Gates 1–4, 5A):** Requires Items **1, 2, 3, 5, 6, 7, and 8** confirmed.
- **Separate explicit approvals required before any mutating or cutover action:** Staging deployment (Path B), Gate 5B (Step 67 E2E + cleanup), Gate 5C (dedicated disposable test stack or formal waiver), migration `--apply`, `ORYNX_MEMORY_SERVICE_ENABLED=true`, gateway `MEMORY_SERVICE_URL` switch, and production cutover.
