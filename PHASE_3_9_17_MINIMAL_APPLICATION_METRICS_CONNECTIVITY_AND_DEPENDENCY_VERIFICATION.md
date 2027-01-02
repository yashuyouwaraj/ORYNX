# ORYNX Phase 3.9.17 — Minimal Application Metrics Connectivity & Dependency Verification

## A. Executive summary

All runtime dependencies, network/DNS paths, metrics endpoints, model-cache checksums, and resource budgets for `memory-service:9100` and `local-embedding-service:8087` are verified **without starting any container**.

- **DNS root cause confirmed:** `no such host` in Phase 3.9.16 occurred solely because both target containers are stopped; network/subnet config (`orynx_orynx-monitoring`, `172.29.22.0/24`) matches `PrometheusMetricsServer`.
- **Two important staleness findings discovered:**
  1. Cached `orynx-memory-service:latest` (`2026-12-08`) predates Phases 3.9.11–3.9.15 semantic metrics & Flyway `V4` — must be rebuilt (and paired with a **disposable** `postgres:17`, not `orynx_postgres_data`) to verify current metrics.
  2. Existing stopped container `orynx-local-embedding-service-1` is attached only to `orynx_orynx-backend` (predates Phase 3.9.11 adding `orynx-monitoring`) — must be launched as a fresh temporary container on `orynx_orynx-monitoring` with `--network-alias local-embedding-service`.
- **Host RAM constraint (`1.91 GB / 13.86 GB` free):** Starting both application targets plus PostgreSQL, Redis, and Prometheus together (`~1.20–1.50 GB` actual / `2.18 GB` limit) is tight; **sequential single-target verification** (Option 1 then Option 2 below) keeps peak usage around `~500–700 MiB`.
- **Offline tests pass:** Python `8/8`, `memory-service` metrics/monitoring `8/8`, both Compose configs exit `0`. Zero containers started; semantic memory disabled; both allowlists empty.

---

## B. Preflight

| Item | Observed Value |
|---|---|
| Git branch | `main` |
| Git HEAD | `2144fd269ee7f23451b62a592fbaf2eab87a4f03` |
| Working tree | `M PHASE_3_9_16_LIVE_MONITORING_BRINGUP_AND_OBSERVABILITY_VERIFICATION.md` |
| Host RAM (free / total) | `1.91 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.47 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`6.70 GiB` allocated) |
| Containers (running / stopped) | `0` / `18` |
| Volumes / networks | `8` volumes / `3` networks (`orynx_orynx-monitoring` `172.29.22.0/24`, `orynx_orynx-backend` `172.18.0.0/16`, `orynx_orynx-edge`) |
| Compose validation | Base exit `0`; multi-execution exit `0` |

### Cached image inventory

| Image | Digest (`sha256`) | Built | Size | Notes |
|---|---|---|---|---|
| `orynx-local-embedding-service:latest` | `208385aafc546bf9d408c15349fe972618217a112ce919bc99b8037c5b7542e8` | `2027-01-02T09:13:32Z` | `520 MB` | Current (Phase 3.9.11+) |
| `orynx-memory-service:latest` | `bd02d02172871d534857a4f2ab0ed697b026cff6ee58bbdac5cc64a87f58e36f` | `2026-12-08T13:37:44Z` | `469 MB` | **Stale** (predates Phases 3.9.11–3.9.15) |
| `postgres:17` | `1b1eb5b6a5814539681da4115da7c68dba070af277f94e0a771b05d3b2ff4b3a` | `2026-12-19` | `672 MB` | Cached |
| `redis:7` | `19f8c410eb398a34e767a592fbaf2eab87a4f03` *(full: `19f8c410eb398a34e767a57c9fd37cb9fb6e8c7b34439db8e8b856d861c10669`)* | `2026-12-19` | `170 MB` | Cached |
| `prom/prometheus:v2.55.1` | `2659f4c2ebb718e7695cb9b25ffa7d6be64db013daba13e05c875451cf51b0d3` | `2024-11-06` | `407 MB` | Cached |
| `qdrant/qdrant:v1.13.6` | `bd67306b6cc7...` | — | `284 MB` | Cached (not required for metrics check) |

---

## C. Memory-service dependency graph

| Dependency | Classification | Detail |
|---|---|---|
| PostgreSQL 17 | **Mandatory at startup** | `spring-boot-starter-data-jpa` (`ddl-auto=validate`) + Flyway (`validate-on-migrate=true`) |
| Redis 7 | Optional / lazy | JWT revocation only; `MemoryRedisConfig` uses `DnsResolvers.UNRESOLVED` (lazy reconnect) |
| `auth-service` | Compose `depends_on` only | JWKS fetched only when validating JWT requests; not needed to start or serve `/metrics` |
| Kafka | **Not used** | Zero Kafka dependency in `services/memory-service/pom.xml` |
| Qdrant | **Not required** | Semantic memory disabled (`enabled=false`) |
| `local-embedding-service` | **Not required** | Provider `none` |
| OTel Collector | Optional | Disabled via `OTEL_JAVAAGENT_ENABLED=false` |

`memory-service` can start safely with `enabled=false`, `indexer-enabled=false`, `provider=none`, empty allowlist, and a **disposable** `postgres:17` (avoiding any migration against existing `orynx_postgres_data`).

---

## D. Local embedding dependency graph

- **External service dependencies:** **None** (100% standalone FastAPI + ONNX Runtime CPU).
- Requires only: cached `orynx-local-embedding-service:latest`, read-only model mount (`:ro`), `ORYNX_EMBED_MODEL_DIR=/models/multilingual-e5-small`, `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` (ephemeral random token; not printed), and attachment to `orynx_orynx-monitoring` with alias `local-embedding-service`.
- Existing stopped container `orynx-local-embedding-service-1` is attached **only** to `orynx_orynx-backend` (`Networks=orynx_orynx-backend`), so `docker start` would NOT expose it to Prometheus on `orynx_orynx-monitoring`.

---

## E. Network and DNS analysis

- `orynx_orynx-monitoring`: `bridge`, subnet `172.29.22.0/24` — matches `ORYNX_OBSERVABILITY_METRICS_NETWORK_PREFIX=172.29.22.` and `PrometheusMetricsServer.isAllowedAddress(...)`.
- `orynx_orynx-backend`: `bridge`, subnet `172.18.0.0/16`.
- `orynx-memory-service-1` has networks `orynx_orynx-backend` + `orynx_orynx-monitoring` (aliases `memory-service`).
- `orynx-local-embedding-service-1` lacks `orynx_orynx-monitoring` (stale stopped container).
- Phase 3.9.16 `no such host` errors resulted solely from targets being stopped. Zero host ports are required.

---

## F. Metrics endpoint analysis

- **`memory-service` (`PrometheusMetricsServer.java`):** port `9100`, path `/metrics`, starts unconditionally when `orynx.observability.metrics.enabled=true` (even while semantic memory is disabled), binds `172.29.22.*` / loopback, rejects non-matching client IPs with `403`, no auth credentials exposed.
- **`local-embedding-service` (`app/main.py`):** port `8087`, path `/metrics`, no auth required on `/metrics`, `/health/live`, or `/health/ready`, exports `orynx_local_embed_model_ready` and all counters/gauges immediately without needing an embedding request; `uvicorn.access` logging disabled.

---

## G. Model-cache verification

Host directory: `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` (`6` files, zero download needed):

| File | Bytes | SHA-256 | Matches `metadata.json` |
|---|---:|---|---|
| `model_qint8_avx512_vnni.onnx` | `118,346,824` | `dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88` | **YES** |
| `tokenizer.json` | `17,082,730` | `0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39` | **YES** |
| `config.json` / `metadata.json` / `special_tokens_map.json` / `tokenizer_config.json` | `653` / `1,022` / `167` / `443` | Present | **YES** |

---

## H. Resource calculations

| Scenario | Containers | Limit Total | Est. Actual RAM | Verdict at `1.91 GB` Free RAM |
|---|---|---:|---:|---|
| **Option 1 (recommended first)** | `local-embedding-service` (`640m`, obs `~437 MiB`) + `prometheus` (`256m`, obs `~28 MiB`) | `896 MiB` | `~465–565 MiB` | **SAFE** |
| **Option 2 (separate run)** | rebuilt `memory-service` (`512m`) + disposable `postgres:17` (`512m`) + `prometheus` (`256m`) | `1,280 MiB` | `~500–700 MiB` | **SAFE** (after Option 1 stops) |
| Combined (both + Redis) | `memory-service` + `postgres` + `redis` + `embedder` + `prometheus` | `2,176 MiB` | `~1.20–1.50 GB` | **TIGHT** (not recommended while free RAM is `1.91 GB`) |

---

## I. Feature-flag and authorization checks

- `memory-service`: `enabled=false`, `indexer-enabled=false`, `embedding-provider=none`, `allowed-org-ref-ids=` (empty).
- `orchestrator-service`: `orynx.ai.kernel.semantic-memory.enabled=false`, `allowed-org-ref-ids=` (empty).
- Zero automatic reindexing, zero paid provider fallback, zero model downloads, zero public ports, `.env` untouched.

---

## J. Offline tests and validation

| Suite | Result |
|---|---|
| `services/local-embedding-service/tests/test_service.py` (`PYTHONDONTWRITEBYTECODE=1`) | **8 passed, 1 warning, 0 failed** (`1.66s`) |
| `MemoryMetricsTest` + `SemanticMemoryPhase3914MonitoringVerificationTest` | **8 passed, 0 skipped, 0 failed** (`5.48s`) |
| `docker compose config --quiet` (base + multi-execution) | **exit `0`** / **exit `0`** |
| Phase 3.9.15 offline `promtool` baseline | `54` alert, `81` recording, `23` rule-test groups **PASS** |

---

## K. Proposed minimal startup plan (Awaiting Explicit Authorization)

### Option 1 — Independent Embedding Service + Prometheus (`~465–565 MiB` actual, zero build)

- **Containers:** `orynx-embed-3917-verify` (`orynx-local-embedding-service@sha256:208385aafc54...`, `640m`/`1.0` CPU, `--read-only`, `--tmpfs /tmp`, `--cap-drop ALL`, `--security-opt no-new-privileges:true`, `:ro` model mount, `--network orynx_orynx-monitoring --network-alias local-embedding-service`, zero host ports) + `orynx-prom-3917-verify` (`prom/prometheus@sha256:2659f4c2ebb7...`, `256m`/`0.5` CPU, `--read-only`, `64m` tmpfs `/prometheus`, `:ro` config mounts, zero host ports).
- **Cleanup:** `docker rm -f orynx-prom-3917-verify orynx-embed-3917-verify`.

### Option 2 — Rebuilt Memory-Service + Disposable PostgreSQL 17 + Prometheus (`~500–700 MiB` actual)

- **Requires explicit approval to rebuild** `orynx-memory-service` image (cached image is from `2026-12-08`) and start disposable `postgres:17` (`--tmpfs /var/lib/postgresql/data`, **not** `orynx_postgres_data`), `memory-service` (`enabled=false`, `indexer-enabled=false`, `provider=none`, empty allowlist, `OTEL_JAVAAGENT_ENABLED=false`, `ORYNX_OBSERVABILITY_METRICS_ENABLED=true`, `9100`), and `orynx-prom-3917-verify`.
- **Zero host ports; zero existing volumes touched.**
- **Cleanup:** `docker rm -f orynx-prom-3917-verify orynx-mem-3917-verify orynx-pg-3917-verify`.

---

## L. Explicit startup authorization status

`NOT RECEIVED`

---

## M. Actual startup evidence

`APPLICATION STARTUP NOT PERFORMED — AWAITING EXPLICIT AUTHORIZATION`

---

## N. Cleanup

Not required (`0` containers started; `18` existing stopped containers & `8` volumes untouched).

---

## O. Git integrity

- Branch: `main`
- HEAD: `2144fd269ee7f23451b62a592fbaf2eab87a4f03`
- Existing modified: `PHASE_3_9_16_LIVE_MONITORING_BRINGUP_AND_OBSERVABILITY_VERIFICATION.md`
- Untracked added: `PHASE_3_9_17_MINIMAL_APPLICATION_METRICS_CONNECTIVITY_AND_DEPENDENCY_VERIFICATION.md`
- `.env` modified: **no**; tracked `.pyc` untouched; zero commits/pushes.

---

## P. Remaining blockers

1. Explicit authorization for Option 1 (and/or Option 2).
2. Rebuilding `orynx-memory-service:latest` (stale `2026-12-08` image) before verifying current semantic metrics.
3. Host free RAM (`1.91 GB / 13.86 GB`) favors sequential single-target verification over simultaneous multi-service startup.
4. No canary organization identifier designated.

---

## Q. Final verdict

`PHASE 3.9.17 PARTIAL — DEPENDENCIES VERIFIED, STARTUP NOT AUTHORIZED`
