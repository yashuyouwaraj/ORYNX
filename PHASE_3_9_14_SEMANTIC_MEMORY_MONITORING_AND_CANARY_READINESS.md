# ORYNX Phase 3.9.14 — Semantic Memory Monitoring Verification & Canary Readiness

## A. Executive summary

Offline monitoring validation, real Micrometer-to-Prometheus scrape verification, and organization-scoped canary readiness checks are **complete**. **Live Prometheus / `promtool` container verification was NOT executed** because `promtool` is absent on the host and starting containers requires explicit authorization.

- **Static YAML & Compose validation:** PASS (`docker compose config --quiet` exit `0` for both base and multi-execution overlays; all `6` monitoring YAML files valid; `54` unique alerts across all groups, zero duplicates).
- **Real `PrometheusMeterRegistry.scrape()` cross-check:** PASS — every `orynx_memory_*` metric referenced by the `12` semantic-memory alerts appears verbatim in actual Prometheus scrape output with bounded low-cardinality tags.
- **Focused regression suites:** `memory-service` **28 passed / 7 skipped / 0 failed** (`35` run); `orchestrator-service` **20 passed / 0 skipped / 0 failed** (`20` run).
- **Zero containers started; `.env` untouched; all semantic-memory feature flags disabled; both organization allowlists empty.**

---

## B. Preflight

| Item | Observed Value |
|---|---|
| Git branch | `main` |
| Git HEAD | `6f8f30e9cb9864bd80ac85d5616f54629e5baed3` |
| Initial working tree | Clean (`STATUS_COUNT=0`; Phase 3.9.13 committed) |
| Host RAM (free / total) | `2.46 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.55 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`0` running containers) |
| Cached Prometheus image | `prom/prometheus:v2.55.1` (`2659f4c2ebb7`, `407MB`) |
| Host `promtool` binary | **Not installed** (`HOST_PROMTOOL=False`) |
| Feature flags | `enabled=false`, `indexer-enabled=false`, `provider=none`, `ai-kernel.semantic-memory.enabled=false` |
| Allowlists | Both empty (`""` / `List.of()` / `Set.of()`) |

---

## C. Monitoring architecture

- **Internal network:** `orynx-monitoring` (`172.29.22.0/24`).
- **Scrape jobs (`15s` global interval, `15s` evaluation interval, rule path `/etc/prometheus/rules/*.yml`, Alertmanager `alertmanager:9093`):**
  - `orynx-backend` (`metrics_path: /metrics`): includes `memory-service:9100` (no public port; `PrometheusMetricsServer` restricts clients to loopback + `172.29.22.*` prefix).
  - `local-embedding-service` (`metrics_path: /metrics`, `scrape_interval: 15s`, label `service: local-embedding-service`): scrapes `local-embedding-service:8087` (no public port; `read_only: true`, `cap_drop: [ALL]`, `no-new-privileges:true`).
  - Both `monitoring/prometheus/prometheus.yml` and `monitoring/prometheus/prometheus.multi-execution.yml` carry identical semantic-memory scrape definitions (`10` jobs each, zero duplicates, zero credentials).
- **Qdrant observability:** Qdrant exposes `6333` only on `orynx-backend` (no public port, not directly scraped). Observed indirectly via `memory-service`'s `orynx_memory_qdrant_*` metrics.
- **Alertmanager:** `monitoring/alertmanager/alertmanager.yml` parses cleanly and routes `critical` and `warning` alerts with inhibition rules.

---

## D. Prometheus validation

| Check | Command / Tool | Exit / Result |
|---|---|---|
| Base Compose validation | `docker compose config --quiet` | `0` (**PASS**) |
| Multi-execution Compose validation | `docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml config --quiet` | `0` (**PASS**) |
| Python YAML audit (`6` files) | `yaml.safe_load` over `prometheus.yml`, `prometheus.multi-execution.yml`, `alert-rules.yml`, `slo-recording-rules.yml`, `alertmanager.yml`, `rules-test.yml` | `0` (**PASS**; `54` total alerts, `54` unique) |
| Java structural + real `PrometheusMeterRegistry.scrape()` | `SemanticMemoryPhase3914MonitoringVerificationTest` | **3/3 PASS** |
| Host `promtool` validation | `Get-Command promtool` | **NOT AVAILABLE** |
| Container-based `promtool check config/rules/test` | Cached `prom/prometheus:v2.55.1` (`2659f4c2ebb7`) | **NOT EXECUTED** (requires explicit container authorization) |

### Proposed zero-download `promtool` authorization command (not executed)

- **Image:** `prom/prometheus:v2.55.1` (already cached, zero network download)
- **RAM estimate:** `<128 MiB` ephemeral (removed immediately via `--rm`)
- **Volumes / state:** read-only mount of `./monitoring/prometheus` only; zero persistent volumes modified
- **Commands:**
  ```powershell
  docker run --rm --entrypoint promtool -v "${PWD}\monitoring\prometheus:/etc/prometheus:ro" prom/prometheus:v2.55.1 check config /etc/prometheus/prometheus.yml
  docker run --rm --entrypoint promtool -v "${PWD}\monitoring\prometheus:/etc/prometheus:ro" prom/prometheus:v2.55.1 check rules /etc/prometheus/rules/alert-rules.yml
  ```

---

## E. Alert audit (12 semantic-memory alerts in `orynx_semantic_memory_alerts`)

All `12` alerts pass structural, balanced-expression, valid-duration, bounded-label, and real-instrumentation cross-checks. **Note:** `promtool` PromQL evaluation has NOT been run yet.

| # | Alert Name | Expression | Referenced Metric(s) | Source | Severity / For | Impact & Recommended First Action | Status |
|---|---|---|---|---|---|---|---|
| 1 | `SemanticEmbeddingFailureRateHigh` | `sum(rate(orynx_memory_embedding_errors_total[5m])) > 0.1` | `orynx_memory_embedding_errors_total` | `MemoryMetrics.java` | `warning` / `3m` | Indexing/search degraded; check `local-embedding-service` logs/health | Static + Scrape PASS |
| 2 | `SemanticEmbeddingLatencyHigh` | `sum(rate(orynx_memory_embedding_latency_seconds_sum[5m])) / clamp_min(sum(rate(orynx_memory_embedding_latency_seconds_count[5m])), 1e-9) > 2.0 and sum(increase(orynx_memory_embedding_latency_seconds_count[5m])) >= 5` | `orynx_memory_embedding_latency_seconds_{sum,count}` | `MemoryMetrics.java` | `warning` / `3m` | High lag/latency; check CPU & concurrency | Static + Scrape PASS |
| 3 | `LocalEmbeddingModelNotReady` | `orynx_local_embed_model_ready == 0` | `orynx_local_embed_model_ready` | `app/main.py` | `critical` / `2m` | Local inference unavailable; pause indexing, inspect model mount | Static + Source PASS |
| 4 | `QdrantRequestFailuresDetected` | `sum(rate(orynx_memory_qdrant_errors_total[5m])) > 0.05` | `orynx_memory_qdrant_errors_total` | `MemoryMetrics.java` | `warning` / `3m` | Vector ops failing; check Qdrant health/auth, outbox retains writes | Static + Scrape PASS |
| 5 | `QdrantLatencyHigh` | `sum(rate(orynx_memory_qdrant_latency_seconds_sum[5m])) / clamp_min(sum(rate(orynx_memory_qdrant_latency_seconds_count[5m])), 1e-9) > 1.0 and sum(increase(orynx_memory_qdrant_latency_seconds_count[5m])) >= 5` | `orynx_memory_qdrant_latency_seconds_{sum,count}` | `MemoryMetrics.java` | `warning` / `3m` | Slow search/upsert; inspect Qdrant memory/collection | Static + Scrape PASS |
| 6 | `SemanticOutboxBacklogHigh` | `orynx_memory_index_outbox_pending > 100` | `orynx_memory_index_outbox_pending` | `MemoryMetrics.java` (eager gauge) | `warning` / `5m` | Delayed indexing; inspect worker & downstream latency | Static + Scrape PASS |
| 7 | `SemanticOutboxOldestEventStale` | `orynx_memory_index_outbox_oldest_pending_age_seconds > 300` | `orynx_memory_index_outbox_oldest_pending_age_seconds` | `MemoryMetrics.java` (eager gauge) | `warning` / `5m` | Stalled worker/lag; inspect leases & retries | Static + Scrape PASS |
| 8 | `SemanticOutboxDeadLetterDetected` | `orynx_memory_index_outbox_dead_letter > 0` | `orynx_memory_index_outbox_dead_letter` | `MemoryMetrics.java` (eager gauge) | `critical` / `2m` | Non-retryable/exhausted events; inspect redacted reason, do not blind-replay | Static + Scrape PASS |
| 9 | `SemanticOutboxRetryRateElevated` | `rate(orynx_memory_index_retries_total[5m]) > 0.2` | `orynx_memory_index_retries_total` | `MemoryMetrics.java` | `warning` / `3m` | Transient indexing errors; inspect embedder/Qdrant | Static + Scrape PASS |
| 10 | `SemanticSearchLatencyHigh` | `sum(rate(orynx_memory_semantic_search_latency_seconds_sum[5m])) / clamp_min(sum(rate(orynx_memory_semantic_search_latency_seconds_count[5m])), 1e-9) > 2.0 and sum(increase(orynx_memory_semantic_search_latency_seconds_count[5m])) >= 5` | `orynx_memory_semantic_search_latency_seconds_{sum,count}` | `MemoryMetrics.java` | `warning` / `3m` | Slow retrieval; check embedder/Qdrant/PG post-verify | Static + Scrape PASS |
| 11 | `SemanticSearchErrorsElevated` | `sum(rate(orynx_memory_semantic_search_errors_total[5m])) > 0.05` | `orynx_memory_semantic_search_errors_total` | `MemoryMetrics.java` | `warning` / `3m` | Failing queries; disable AI Kernel retrieval if sustained | Static + Scrape PASS |
| 12 | `SemanticAuthDenialSpike` | `sum(increase(orynx_memory_semantic_auth_denials_total[5m])) >= 20` | `orynx_memory_semantic_auth_denials_total` | `MemoryMetrics.java` | `warning` / `2m` | Misconfig, revoked access, or probing; audit org allowlist & auth logs | Static + Scrape PASS |

---

## F. Instrumentation audit

- **Eagerly registered gauges (verified `0.0` at idle):** `orynx_memory_index_outbox_pending`, `orynx_memory_index_outbox_dead_letter`, `orynx_memory_index_outbox_oldest_pending_age_seconds`, `orynx_memory_index_last_success_timestamp_seconds`.
- **Counters/timers:** Lazy-registered on first event; verified verbatim in `PrometheusMeterRegistry.scrape()`.
- **Phase 3.9.13 auth-denial tag:** `orynx_memory_semantic_auth_denials_total{operation="index"}` verified exported alongside `search`, `reindex`, `replay`, `status`.
- **Bounded labels:** Zero `userId`, `orgId`, `orgRefId`, `tenantId`, `missionId`, `memoryKey`, `query`, or credential values anywhere.
- **Local embedding readiness:** `/health/live` reports process liveness; `/health/ready` (`503` if model missing) and `orynx_local_embed_model_ready` (`0`/`1`) report model readiness.
- **Honest observability gaps identified:**
  1. `monitoring/prometheus/tests/rules-test.yml` has `13` unit tests total and **`0` tests covering the 12 semantic-memory alerts**.
  2. **Qdrant is not directly scraped** — Qdrant outages/auth errors surface via `memory-service` `orynx_memory_qdrant_*` metrics only.
  3. **Outbox gauges refresh inside `processPendingOutboxBatch()`** when `enabled=true` — while idle/disabled they remain `0`.
  4. **No dedicated `LocalEmbeddingServiceDown` alert** beyond generic `PrometheusTargetDown`.

---

## G. Live verification

| Stage | Status |
|---|---|
| Not attempted | Container startup, live scraping, rule loading, alert evaluation, pending, firing, delivery |
| Started | **No** (`0` running containers) |
| Healthy | **Not attempted** |
| Scraped | **Not attempted** |
| Rule loaded | **Not attempted** |
| Evaluated | **Not attempted** |
| Fired | **Not attempted** |

---

## H. Organization canary readiness

Phase 3.9.13 gating verified in place:
- Both allowlists (`ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS`) default to **empty** (deny all orgs).
- Both global flags default to `false`; provider defaults to `none`.
- Configuration sync: during any authorized canary, both env vars must receive the **exact same canonical numeric `orgRefId`**; if mismatched, `memory-service` remains authoritative and denies unlisted orgs fail closed.
- **Controlled Activation Checklist (NOT executed):**
  1. User supplies explicit safe test `orgRefId`.
  2. Confirm organization `ACTIVE`.
  3. Confirm membership `ACTIVE`.
  4. Verify tenant/org ownership.
  5. Explicit approval to populate both allowlists.
  6. Explicit approval to enable relevant semantic flags.
  7. Confirm zero other organizations enabled.
  8. Confirm Prometheus targets healthy.
  9. Confirm `12` semantic alert rules loaded.
  10. Confirm `local-embedding-service` ready (`orynx_local_embed_model_ready == 1`).
  11. Confirm Qdrant authenticated & healthy.
  12. Create synthetic memory.
  13. Execute controlled indexing.
  14. Verify authorized retrieval.
  15. Verify cross-org denial.
  16. Verify deletion & expiry.
  17. Confirm rollback readiness.

---

## I. Operational thresholds

| Area | Metric | Existing Threshold | Proposed Action (Responder: On-call Platform/Backend) |
|---|---|---|---|
| Embedding | `orynx_local_embed_model_ready` | `== 0` for `2m` (`critical`) | Pause indexing; inspect model mount & container |
| Embedding | `orynx_memory_embedding_errors_total` | `rate[5m] > 0.1/s` for `3m` (`warning`) | Investigate embedder health/auth |
| Qdrant | `orynx_memory_qdrant_errors_total` | `rate[5m] > 0.05/s` for `3m` (`warning`) | Pause indexing/retrieval; inspect Qdrant & `QDRANT_API_KEY` |
| Outbox | `orynx_memory_index_outbox_oldest_pending_age_seconds` | `> 300s` for `5m` (`warning`) | Investigate worker leases/retries |
| Outbox | `orynx_memory_index_outbox_dead_letter` | `> 0` for `2m` (`critical`) | Inspect redacted error classification; no blind replay |
| Retrieval | `orynx_memory_semantic_search_errors_total` | `rate[5m] > 0.05/s` for `3m` (`warning`) | Disable AI Kernel semantic retrieval |
| Authorization | `orynx_memory_semantic_auth_denials_total` | `increase[5m] >= 20` for `2m` (`warning`) | Audit allowlist sync & access logs |
| Resource | Container RAM (`mem_limit`) | `640m` embedder / `512m` Qdrant / `512m` memory-service *(provisional alert threshold: `>85%`)* | Reduce workload / pause indexing |

---

## J. Rollback procedure

Non-destructive order of operations:
1. Disable AI Kernel semantic retrieval (`ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false`).
2. Disable memory-service indexer (`ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false`).
3. Remove canary `orgRefId` from both `ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS` and `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS`.
4. Verify pending `UPSERT` events are no longer processed while required `DELETE` events remain preserved and processable.
5. Preserve PostgreSQL authoritative records and pending outbox rows; do not trigger bulk reindexing, drop Qdrant collections, or revert Flyway migrations.
6. Confirm ordinary mission execution continues cleanly.

---

## K. Tests

| Suite | Run | Passed | Skipped | Failed | Notes |
|---|---:|---:|---:|---:|---|
| `memory-service` (9 classes) | `35` | `28` | `7` | `0` | Includes new `SemanticMemoryPhase3914MonitoringVerificationTest` (`3/3`); skipped: `6` live-HTTP embedder IT + `1` full-infra E2E |
| `orchestrator-service` (5 classes) | `20` | `20` | `0` | `0` | Phase 3.9.13 gating, AI Kernel integration, context helper, ownership contracts |
| Compose & YAML static checks | `8` | `8` | `0` | `0` | Both Compose configs exit `0`; `6` monitoring YAML files valid |
| Python tests | — | — | — | — | Not run (zero Python files modified) |

---

## L. Git integrity

- Branch: `main`
- HEAD: `6f8f30e9cb9864bd80ac85d5616f54629e5baed3`
- Modified tracked files: **none**
- Untracked files added:
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase3914MonitoringVerificationTest.java`
  - `PHASE_3_9_14_SEMANTIC_MEMORY_MONITORING_AND_CANARY_READINESS.md`
- `.env` modified: **no**
- Commits / pushes: **none**

---

## M. Activation status

`SEMANTIC MEMORY ACTIVATION NOT PERFORMED`

`NO ORGANIZATION ENABLED`

---

## N. Final verdict

`PHASE 3.9.14 PARTIAL — STATIC VALIDATION COMPLETE, LIVE MONITORING DEFERRED`
