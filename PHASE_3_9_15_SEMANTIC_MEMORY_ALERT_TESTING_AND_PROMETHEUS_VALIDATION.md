# ORYNX Phase 3.9.15 — Semantic Memory Alert Rule Testing & Prometheus Validation

## A. Executive summary

Phase 3.9.15 closed the semantic-memory alert-rule test gap, fixed stale outbox gauge refresh during disabled-state `DELETE` preservation and authorized replay, added strict metric-label safety tests, and validated all monitoring YAML and Compose configurations offline. **`promtool` container validation remains pending explicit user authorization** (`promtool` is absent on the host; `0` containers started).

- All **`12`** alerts in `orynx_semantic_memory_alerts` now have positive firing, pending-duration (`for`), and exact threshold-boundary negative tests in `monitoring/prometheus/tests/rules-test.yml` (`23` total rule-test groups).
- Local embedding scrape-down coverage is tested via existing `PrometheusTargetDown` (avoiding a duplicate critical alert while `semantic-memory` is opt-in).
- Outbox backlog gauges now refresh on preserved disabled `DELETE` enqueue and authorized `DEAD_LETTER` replay without polling or extra queries for ordinary disabled CRUD.
- `memory-service`: **31 passed / 7 skipped / 0 failed** (`38` run); `orchestrator-service`: **20 passed / 0 skipped / 0 failed** (`20` run); both Compose configs exit `0`.

---

## B. Preflight

| Item | Observed Value |
|---|---|
| Git branch | `main` |
| Git HEAD | `80c4822ddd521087dfa9b6b11046840e4c72408c` |
| Initial working tree | Clean (Phase 3.9.14 committed) |
| Host RAM (free / total) | `3.12 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.55 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`0` running containers) |
| Cached Prometheus image | `prom/prometheus:v2.55.1` (`2659f4c2ebb7`, `407MB`) |
| Host `promtool` binary | **Not installed** (`HOST_PROMTOOL=False`) |
| Actual rule-test path | `monitoring/prometheus/tests/rules-test.yml` *(kept outside `rules/` so Prometheus does not load tests as rule files)* |
| Feature flags & allowlists | All `false` / `none`; both allowlists empty |

---

## C. Existing monitoring architecture

- `prometheus.yml` and `prometheus.multi-execution.yml` share identical `15s` scrape/evaluation intervals, `/etc/prometheus/rules/*.yml` loading, `alertmanager:9093`, `memory-service:9100/metrics` (`orynx-backend`), and `local-embedding-service:8087/metrics` (`local-embedding-service`).
- `slo-recording-rules.yml` was reviewed; no semantic-memory recording rules were added (all 12 alert expressions are already concise, single-service PromQL queries using bounded real metrics).

---

## D. Twelve-alert test coverage (`monitoring/prometheus/tests/rules-test.yml`)

| # | Alert Name | Positive Test | Pending (`for`) Check | Boundary / Negative Test | Status |
|---|---|---|---|---|---|
| 1 | `SemanticEmbeddingFailureRateHigh` | `0.20/s > 0.1` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `0.1/s` → `[]` | Written + Structurally Verified |
| 2 | `SemanticEmbeddingLatencyHigh` | `3.00s > 2.0s` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `2.0s` → `[]` | Written + Structurally Verified |
| 3 | `LocalEmbeddingModelNotReady` | `model_ready == 0` @ `5m` | `1m` (`for: 2m`) → `[]` | Idle `1` & missing series → `[]` | Written + Structurally Verified |
| 4 | `QdrantRequestFailuresDetected` | `0.10/s > 0.05` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `0.05/s` → `[]` | Written + Structurally Verified |
| 5 | `QdrantLatencyHigh` | `2.00s > 1.0s` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `1.0s` → `[]` | Written + Structurally Verified |
| 6 | `SemanticOutboxBacklogHigh` | `150 > 100` @ `10m` | `4m` (`for: 5m`) → `[]` | Idle `0` & exact `100` → `[]` | Written + Structurally Verified |
| 7 | `SemanticOutboxOldestEventStale` | `600s > 300s` @ `10m` | `4m` (`for: 5m`) → `[]` | Idle `0` & exact `300s` → `[]` | Written + Structurally Verified |
| 8 | `SemanticOutboxDeadLetterDetected` | `1 > 0` @ `5m` | `1m` (`for: 2m`) → `[]` | Idle `0` & exact `0` → `[]` | Written + Structurally Verified |
| 9 | `SemanticOutboxRetryRateElevated` | `0.30/s > 0.2` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `0.2/s` → `[]` | Written + Structurally Verified |
| 10 | `SemanticSearchLatencyHigh` | `3.00s > 2.0s` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `2.0s` → `[]` | Written + Structurally Verified |
| 11 | `SemanticSearchErrorsElevated` | `0.10/s > 0.05` @ `10m` | `2m` (`for: 3m`) → `[]` | Idle `0` & exact `0.05/s` → `[]` | Written + Structurally Verified |
| 12 | `SemanticAuthDenialSpike` | `30 >= 20` (`operation="index"`) @ `10m` | `1m` (`for: 2m`) → `[]` | Idle `0` & `15 < 20` → `[]` | Written + Structurally Verified |

---

## E. Prometheus validation

| Check | Status | Command / Exit Code |
|---|---|---|
| Static YAML validation (`6` files incl. `rules-test.yml`) | **PASS** | Python `yaml.safe_load` → `PY_AUDIT_EXIT=0`, `RULES_TEST_GROUPS=23`, `ALL_12_SEMANTIC_ALERTS_COVERED=True` |
| `promtool check config` | **PENDING AUTHORIZATION** | Host `promtool` absent; cached `prom/prometheus:v2.55.1` not started |
| `promtool check rules` | **PENDING AUTHORIZATION** | Same |
| `promtool test rules` | **PENDING AUTHORIZATION** | Same *(note actual path `/etc/prometheus/tests/rules-test.yml`)* |

### Proposed read-only offline `promtool` commands (ephemeral `--rm`, zero download, `<128 MiB` RAM)

```powershell
docker run --rm --entrypoint promtool -v "${PWD}\monitoring\prometheus:/etc/prometheus:ro" prom/prometheus:v2.55.1 check config /etc/prometheus/prometheus.yml
docker run --rm --entrypoint promtool -v "${PWD}\monitoring\prometheus:/etc/prometheus:ro" prom/prometheus:v2.55.1 check rules /etc/prometheus/rules/alert-rules.yml
docker run --rm --entrypoint promtool -v "${PWD}\monitoring\prometheus:/etc/prometheus:ro" prom/prometheus:v2.55.1 test rules /etc/prometheus/tests/rules-test.yml
```

---

## F. Embedding service availability alert

- **Decision:** No duplicate `LocalEmbeddingServiceDown` alert added.
- **Evidence:** When `local-embedding-service:8087` becomes unreachable (`up == 0`), existing `PrometheusTargetDown` fires after `2m` with `severity: warning`, `service: local-embedding-service`, `instance: local-embedding-service:8087` (now explicitly tested in `rules-test.yml` test group 21, which also confirms absent `orynx_local_embed_model_ready` does NOT falsely trigger `LocalEmbeddingModelNotReady`). When the process is up but the model fails to load, `LocalEmbeddingModelNotReady` fires `critical` after `2m`.
- Revisit adding a dedicated `critical` alert only if `local-embedding-service` becomes mandatory/always-on for active production tenants.

---

## G. Outbox gauge behavior

- **Prior gap:** `refreshOutboxBacklogMetrics()` returned early when `!properties.isEnabled()`, leaving gauges stale during disabled-state rollback or preserved `DELETE` enqueue, and was not invoked after authorized `DEAD_LETTER` replay.
- **Minimal fix (`SemanticMemoryService.java`):**
  1. Removed `!properties.isEnabled()` early return inside `refreshOutboxBacklogMetrics()`.
  2. Called `refreshOutboxBacklogMetrics()` after `outboxRepository.save(...)` in `enqueueIndexOperation(...)` (ordinary disabled `UPSERT` and unindexed `DELETE` still return early **before** save — zero extra DB queries while disabled).
  3. Called `refreshOutboxBacklogMetrics()` after successful `replayDeadLetter(...)`.
- **Verification:** `outboxGaugesRefreshOnPreservedDisabledDeleteAndAuthorizedReplayWithoutPolling` proves zero `outboxRepository` interaction for disabled `UPSERT`, immediate gauge update for preserved disabled `DELETE`, and immediate gauge refresh on authorized replay.

---

## H. Metric-label security

- `metricLabelSafetyEnforcesFixedBoundedSetsForAuthDenialsAndOperations` verifies:
  - `orynx_memory_semantic_auth_denials_total` accepts bounded `operation="index"` and collapses arbitrary strings (`"org-123"`, `"user=7"`) to `"other"`.
  - Unknown `operation`/`category` inputs across `recordEmbedding`, `recordQdrant`, `recordQdrantError`, and `recordIndexOutbox` collapse to bounded values with zero high-cardinality or secret leakage.
- `rulesTestFileCoversAllTwelveSemanticAlertsWithPositiveNegativeAndBoundedLabels` confirms zero forbidden labels (`userId`, `orgId`, `orgRefId`, `tenantId`, `missionId`, `workflowId`, `memoryKey`, `secret`, `token`, `password`, `api_key`) in `rules-test.yml`.

---

## I. Compose consistency

- `docker compose config --quiet` → exit `0`.
- `docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml config --quiet` → exit `0`.
- No public metrics ports, no scrape credentials, no duplicate rule loading.

---

## J. Regression test results

| Suite | Run | Passed | Skipped | Failed | Notes |
|---|---:|---:|---:|---:|---|
| `memory-service` (9 classes) | `38` | `31` | `7` | `0` | `SemanticMemoryPhase3914MonitoringVerificationTest`: `6/6`; skipped: `6` live-HTTP embedder IT + `1` full-infra E2E |
| `orchestrator-service` (5 classes) | `20` | `20` | `0` | `0` | Phase 3.9.13 gating, AI Kernel integration, context helper, ownership contracts |
| Compose + YAML static checks | `8` | `8` | `0` | `0` | Both Compose configs exit `0`; `6` monitoring YAML files valid |
| Python tests | — | — | — | — | Not run (zero Python files modified) |

---

## K. Live monitoring status

Not executed (`0` running containers). No live scraping, rule loading, alert evaluation, pending, firing, or delivery claimed.

---

## L. Activation status

`SEMANTIC MEMORY ACTIVATION NOT PERFORMED`

`NO ORGANIZATION ENABLED`

---

## M. Git integrity

- Branch: `main`
- HEAD: `80c4822ddd521087dfa9b6b11046840e4c72408c`
- Modified tracked files:
  - `monitoring/prometheus/tests/rules-test.yml`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryService.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase3914MonitoringVerificationTest.java`
- Untracked: `PHASE_3_9_15_SEMANTIC_MEMORY_ALERT_TESTING_AND_PROMETHEUS_VALIDATION.md`
- `.env` modified: **no**
- Commits / pushes: **none**

---

## N. Remaining limitations

- `promtool` (`check config`, `check rules`, `test rules`) awaits explicit user authorization to run the ephemeral cached `prom/prometheus:v2.55.1` container.
- Live Prometheus scraping and alert firing remain unverified.
- No canary organization identifier has been designated.

---

## O. Final verdict

`PHASE 3.9.15 PARTIAL — ALERT TESTS COMPLETE, PROMTOOL PENDING`
