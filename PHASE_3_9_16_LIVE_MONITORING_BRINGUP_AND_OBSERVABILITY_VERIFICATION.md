# ORYNX Phase 3.9.16 — Semantic Memory Live Monitoring Bring-Up & Observability Verification

## A. Executive summary

Preflight, monitoring-topology inspection, resource safety budgeting, Compose validation, Alertmanager static audit, and **authorized isolated live Prometheus verification (`orynx-prom-3916-verify`)** are **complete**.

- `orynx-prom-3916-verify` started from cached `prom/prometheus@sha256:2659f4c2ebb718e7695cb9b25ffa7d6be64db013daba13e05c875451cf51b0d3` (`--pull=never`, zero host ports, `read-only` rootfs, `64m` tmpfs `/prometheus`, `256m` memory limit, `0.5` CPUs) and reached `Ready` & `Healthy` in ~2s.
- Config loaded in `198.59ms`; live `/api/v1/rules` verified **`11` rule groups, `54` alert rules, `81` recording rules, `0` evaluation errors**; all **`12`** semantic-memory alerts reported **`health=ok`, `state=inactive`**.
- Live `/api/v1/targets` discovered all **`16`** active targets; `memory-service:9100` and `local-embedding-service:8087` accurately reported `down` (`no such host` because those application containers are stopped and were not started).
- Peak observed container usage: **`27.82 MiB / 256 MiB` (`10.87%`), `0.72%` CPU, `19` PIDs**.
- Cleanup complete: `orynx-prom-3916-verify` removed; `0` running containers; `18` existing stopped containers & `8` volumes untouched; semantic-memory flags disabled and both allowlists empty.

---

## B. Preflight

| Item | Observed Value |
|---|---|
| Git branch | `main` |
| Git HEAD | `a07aac31f8ade4569469fa5a4d452f99e3d61b1f` |
| Initial working tree | Clean (Phase 3.9.15 committed) |
| Host RAM (free / total) | `2.44 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.49 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`6.70 GiB` allocated, `16` vCPUs) |
| Containers (running / total) | `0` / `18` |
| Compose projects running | `[]` |
| Existing monitoring volumes | `orynx_orynx_prometheus_data`, `orynx_orynx_alertmanager_data`, `orynx_orynx_grafana_data`, `orynx_orynx_loki_data`, `orynx_orynx_tempo_data` *(all untouched)* |
| Existing ORYNX networks | `orynx_orynx-backend`, `orynx_orynx-edge`, `orynx_orynx-monitoring` |
| Cached Prometheus image | `prom/prometheus:v2.55.1` (`sha256:2659f4c2ebb718e7695cb9b25ffa7d6be64db013daba13e05c875451cf51b0d3`, `407 MB`) |
| Compose validation | `docker compose config --quiet` → exit `0`; multi-execution overlay → exit `0` |
| Feature flags & allowlists | All `false` / `none`; both allowlists empty |

---

## C. Monitoring topology

- Network: `orynx_orynx-monitoring` (`bridge`).
- Expected semantic-memory targets:
  - `memory-service:9100/metrics` (`job="orynx-backend"`) — **currently stopped**
  - `local-embedding-service:8087/metrics` (`job="local-embedding-service"`) — **currently stopped**
- Prometheus uses read-only mounts for `prometheus.yml` and `rules/*.yml`; Alertmanager (`alertmanager:9093`) and Grafana are **not** required to start Prometheus and remain excluded from the minimal runtime request.

---

## D. Startup authorization

**Authorization status:** `RECEIVED` (explicit user authorization for `orynx-prom-3916-verify` only)

| Field | Executed Value |
|---|---|
| Image & digest | `prom/prometheus@sha256:2659f4c2ebb718e7695cb9b25ffa7d6be64db013daba13e05c875451cf51b0d3` (`--pull=never`) |
| Container ID | `d5da4cf38f68faae198ff47dfe159a7f824aa4f93936d6d6cbf4334b26e77f7c` (`2027-01-02T13:27:06.2891631Z`) |
| Memory / CPU limit | `256m` (`268435456` bytes) / `0.5` CPUs |
| Network | Existing `orynx_orynx-monitoring` bridge |
| Port exposure | `Ports={"9090/tcp":null}` (zero host ports; container `127.0.0.1:9090` only) |
| Storage | `ReadonlyRootfs=true`, read-only config mounts, disposable `tmpfs /prometheus:size=64m,mode=1777` |
| Dependencies started | **None** (no Alertmanager, Grafana, Qdrant, embedder, or backend started) |
| Cleanup | `docker rm -f orynx-prom-3916-verify` |

---

## E. Prometheus runtime

- Readiness: `/-/ready` → `Prometheus Server is Ready.` (attempt 2); `/-/healthy` → `Prometheus Server is Healthy.`
- Config load: `/api/v1/status/config` → `status=success`, `YAML_LEN=4606`, `totalDuration=198.59ms`.
- Runtime flags verified: `config.file=/etc/prometheus/prometheus.yml`, `storage.tsdb.path=/prometheus`, `storage.tsdb.retention.time=1h`, `storage.tsdb.retention.size=48MiB`, `web.listen-address=127.0.0.1:9090`.
- Logs: clean startup (`TLS disabled` on container loopback only, `TMPFS_MAGIC`), **zero errors, zero secrets**.

---

## F. Target discovery

`/api/v1/targets` returned **`16` active targets**:

| Job | Instance | Health | Duration | Last Error (Expected: Stopped) |
|---|---|---|---:|---|
| `orynx-backend` | `memory-service:9100` | `down` | `7.1317s` | `dial tcp: lookup memory-service on 127.0.0.11:53: no such host` |
| `local-embedding-service` | `local-embedding-service:8087` | `down` | `2.5528s` | `dial tcp: lookup local-embedding-service on 127.0.0.11:53: no such host` |
| Other 14 targets | `alertmanager`, `exporters`, `otel`, `loki`, `tempo`, `prometheus`, backends | `12 down`, `2 unknown` (initial scrape pending) | — | Stopped / not started (not started automatically) |

---

## G. Metric verification

| Query | Live Result | Reason |
|---|---|---|
| `orynx:api:slo_target_availability` | `0.999` | Constant recording rule evaluated live |
| `orynx:workflow:slo_target_success_ratio` | `0.99` | Constant recording rule evaluated live |
| `orynx:backend:availability_ratio` | `0` | Accurate: all backend targets stopped/down |
| `orynx_memory_index_outbox_pending` | `[]` | `memory-service` stopped (no samples scraped) |
| `orynx_local_embed_model_ready` | `[]` | `local-embedding-service` stopped (no samples scraped) |
| `prometheus_tsdb_head_series` | `[]` | Self-scrape target `prometheus:9090` unreachable (DNS name only on Compose service) |

Zero sensitive/high-cardinality labels observed.

---

## H. Rule verification

Live `/api/v1/rules` returned:
- **`11` rule groups**
- **`54` alert rules**
- **`81` recording rules**
- **`TOTAL_RULE_ERRORS = 0`**

All `12` semantic-memory alerts in `orynx_semantic_memory_alerts` (group eval time `0.00176s`, `lastEval=2027-01-02T13:27:14.127462896Z`):

| Alert Name | Health | State | Eval Time | Error |
|---|---|---|---:|---|
| `SemanticEmbeddingFailureRateHigh` | `ok` | `inactive` | `0.00048s` | `''` |
| `SemanticEmbeddingLatencyHigh` | `ok` | `inactive` | `0.00022s` | `''` |
| `LocalEmbeddingModelNotReady` | `ok` | `inactive` | `0.00015s` | `''` |
| `QdrantRequestFailuresDetected` | `ok` | `inactive` | `0.00008s` | `''` |
| `QdrantLatencyHigh` | `ok` | `inactive` | `0.00019s` | `''` |
| `SemanticOutboxBacklogHigh` | `ok` | `inactive` | `0.00005s` | `''` |
| `SemanticOutboxOldestEventStale` | `ok` | `inactive` | `0.00005s` | `''` |
| `SemanticOutboxDeadLetterDetected` | `ok` | `inactive` | `0.00004s` | `''` |
| `SemanticOutboxRetryRateElevated` | `ok` | `inactive` | `0.00006s` | `''` |
| `SemanticSearchLatencyHigh` | `ok` | `inactive` | `0.00021s` | `''` |
| `SemanticSearchErrorsElevated` | `ok` | `inactive` | `0.00006s` | `''` |
| `SemanticAuthDenialSpike` | `ok` | `inactive` | `0.00007s` | `''` |

---

## I. Target-down behavior

Verified offline in Phase 3.9.15 (`rules-test.yml` group 21: `PrometheusTargetDown` fires after `2m` for `local-embedding-service:8087`, absent `orynx_local_embed_model_ready` does not fabricate `LocalEmbeddingModelNotReady`, zero duplicate alert). Live container confirmed `LocalEmbeddingModelNotReady` remained `inactive` when the embedding target was unreachable.

---

## J. Alertmanager

- Static config (`monitoring/alertmanager/alertmanager.yml`): valid YAML, routing + inhibition rules present, `# __WEBHOOK_SLOT__` placeholders (no hardcoded credentials, zero live notification targets).
- Live Alertmanager startup & delivery: **NOT STARTED / NOT AUTHORIZED**.

---

## K. Resource measurements

| Metric | Observed |
|---|---|
| `orynx-prom-3916-verify` memory | **`27.82 MiB / 256 MiB` (`10.87%`)** |
| `orynx-prom-3916-verify` CPU | **`0.72%`** |
| `orynx-prom-3916-verify` PIDs | **`19`** |
| Host RAM free during run | **`1.21 GB / 13.86 GB`** |

---

## L. Cleanup

- Removed `orynx-prom-3916-verify` (`CLEANUP_REMOVED=orynx-prom-3916-verify`).
- Post-cleanup verified: `RUNNING_CONTAINERS=0`, `ALL_CONTAINERS=18` (existing stopped containers untouched), `VOLUMES_COUNT=8` (all existing volumes untouched).

---

## M. Semantic-memory activation status

`SEMANTIC MEMORY ACTIVATION NOT PERFORMED`

`NO ORGANIZATION ENABLED`

---

## N. Git integrity

- Branch: `main`
- HEAD: `2144fd269ee7f23451b62a592fbaf2eab87a4f03` (initial Phase 3.9.16 preflight committed prior to this run)
- Modified in this run: `PHASE_3_9_16_LIVE_MONITORING_BRINGUP_AND_OBSERVABILITY_VERIFICATION.md` only
- `.env` modified: **no**
- Commits / pushes made by agent: **none**

---

## O. Remaining limitations

- Application targets (`memory-service:9100`, `local-embedding-service:8087`) are stopped; live scraping of application metric samples requires those services running during an authorized canary.
- Live Alertmanager delivery remains unauthorized and unverified.
- Host free RAM dipped to `1.21 GB / 13.86 GB` during Docker/WSL activity — keep canary service subsets minimal.
- No canary organization identifier has been designated.

---

## P. Final verdict

`PHASE 3.9.16 PARTIAL — PROMETHEUS LIVE, APPLICATION TARGETS UNAVAILABLE`
