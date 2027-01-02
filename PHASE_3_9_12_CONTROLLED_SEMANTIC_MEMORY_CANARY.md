# ORYNX Phase 3.9.12 — Controlled Semantic Memory Canary Activation

## A. Executive summary

Phase 3.9.12 **Stage A (Readiness Verification & Canary Preparation)** is complete. **Stage B (Actual Canary Activation) was NOT performed** and remains blocked pending explicit prerequisites and separate user authorization.

- **Zero infrastructure containers** were started (`0` running).
- **All semantic-memory feature flags remain disabled** (`enabled=false`, `indexer-enabled=false`, `embedding-provider=none`, `ai-kernel.semantic-memory.enabled=false`).
- **Focused regression suites pass**: Python `8/8`, `memory-service` `48/48` (`7` gated live-infra tests skipped), `orchestrator-service` `20/20`.
- **Static config validation passes**: `docker compose config --quiet` exit `0`; `prometheus.yml`, `prometheus.multi-execution.yml`, and `alert-rules.yml` parse cleanly with `12` semantic-memory alerts matching `15` actual emitted metrics.
- **Stage B blockers identified**:
  1. **No per-organization canary allowlist exists yet** — current semantic flags are global booleans only; enabling them would expose semantic memory to all organizations.
  2. **No designated safe test organization identifier** has been provided by the user.
  3. **`promtool` is not installed on the host**, and live Prometheus scrape/alert evaluation requires explicit container authorization.
  4. **Explicit Stage B activation authorization** has not been received.

---

## B. Preflight

| Item | Observed Value |
|---|---|
| Git branch | `main` |
| Git HEAD | `8b764392488006724396941e5aa26d460cf1e489` |
| Initial working tree | Clean (Phases 3.9.7–3.9.11 committed by user) |
| Host RAM (free / total) | `2.44 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.87 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`0` running containers) |
| Cached Prometheus image | `prom/prometheus:v2.55.1` (`407 MB`, `2659f4c2ebb7`) |
| Host `promtool` binary | **Not installed** |
| Local model cache | `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` (`intfloat/multilingual-e5-small`, rev `614241f622f53c4eeff9890bdc4f31cfecc418b3`, `384` dims, `model_qint8_avx512_vnni.onnx`, sha256 `dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88`) |

### Current semantic-memory feature flags (defaults verified)

| Property | Env Var | Default / Current |
|---|---|---|
| `orynx.memory.semantic.enabled` | `ORYNX_MEMORY_SEMANTIC_ENABLED` | `false` |
| `orynx.memory.semantic.indexer-enabled` | `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED` | `false` |
| `orynx.memory.semantic.embedding-provider` | `ORYNX_EMBED_PROVIDER` | `none` |
| `orynx.ai.kernel.semantic-memory.enabled` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED` | `false` |
| `orynx.memory.service.enabled` | `ORYNX_MEMORY_SERVICE_ENABLED` | `false` |

### Generated Python cache files inspection

Five `.pyc` files under `services/local-embedding-service/` are tracked in Git:

- `services/local-embedding-service/app/__pycache__/__init__.cpython-314.pyc`
- `services/local-embedding-service/app/__pycache__/config.cpython-314.pyc`
- `services/local-embedding-service/app/__pycache__/embedder.cpython-314.pyc`
- `services/local-embedding-service/app/__pycache__/main.cpython-314.pyc`
- `services/local-embedding-service/tests/__pycache__/test_service.cpython-314-pytest-8.4.2.pyc`

`services/local-embedding-service/.gitignore` does **not** exist (`False`). Stage A ran `pytest` with `PYTHONDONTWRITEBYTECODE=1` so these tracked files were **not modified**. **Recommendation (not executed here):** remove them from version control (`git rm --cached`) and add `__pycache__/` and `*.pyc` to `.gitignore` in a separate cleanup commit.

---

## C. Monitoring verification

### 1. Static validation (completed, zero containers)

- `docker compose config --quiet`: **exit 0**.
- `monitoring/prometheus/prometheus.yml`: valid YAML, `10` scrape jobs.
  - `orynx-backend`: `metrics_path: /metrics`, includes `memory-service:9100` (Compose sets `ORYNX_OBSERVABILITY_METRICS_ENABLED: "true"`, `ORYNX_OBSERVABILITY_METRICS_PORT: "9100"`, `expose: ["8086", "9100"]`, networks `orynx-backend` + `orynx-monitoring`).
  - `local-embedding-service`: `metrics_path: /metrics`, `scrape_interval: 15s`, target `local-embedding-service:8087`, label `service: local-embedding-service` (`expose: ["8087"]`, networks `orynx-backend` + `orynx-monitoring`).
- `monitoring/prometheus/prometheus.multi-execution.yml`: valid YAML, `10` scrape jobs, matches the same `memory-service:9100` and `local-embedding-service:8087` definitions.
- `monitoring/prometheus/rules/alert-rules.yml`: valid YAML; group `orynx_semantic_memory_alerts` contains **`12` rules**, each with non-empty `alert`, `expr`, `for`, `labels.severity` (`warning`/`critical`), `annotations.summary`, `annotations.description`, and **zero** high-cardinality or secret labels (`userId`, `orgId`, `tenantId`, `memoryKey`, `token`, `secret`, `api_key`, `password`).
- **Metric cross-check (`15` unique referenced metrics matched 1-to-1 against `MemoryMetrics.java` and `app/main.py`)**:
  - `orynx_local_embed_model_ready`
  - `orynx_memory_embedding_errors_total`
  - `orynx_memory_embedding_latency_seconds_count` / `_sum`
  - `orynx_memory_index_outbox_dead_letter`
  - `orynx_memory_index_outbox_oldest_pending_age_seconds`
  - `orynx_memory_index_outbox_pending`
  - `orynx_memory_index_retries_total`
  - `orynx_memory_qdrant_errors_total`
  - `orynx_memory_qdrant_latency_seconds_count` / `_sum`
  - `orynx_memory_semantic_auth_denials_total`
  - `orynx_memory_semantic_search_errors_total`
  - `orynx_memory_semantic_search_latency_seconds_count` / `_sum`

### 2. `promtool` and live monitoring status

| Check | Status | Reason |
|---|---|---|
| Python YAML + metric cross-check | **PASS** | Static only |
| `promtool check config` / `check rules` | **NOT EXECUTED** | `promtool` absent on host; `prom/prometheus:v2.55.1` cached locally (`407 MB`) but not started without authorization |
| Live Prometheus scrape of `memory-service:9100` & `local-embedding-service:8087` | **NOT EXECUTED** | Container startup requires explicit authorization |
| Live alert-rule loading & evaluation | **NOT EXECUTED** | Container startup requires explicit authorization |

**Proposed authorized validation command (not run):**
Use the already-cached `prom/prometheus:v2.55.1` image in an ephemeral container with `--entrypoint promtool` and read-only mount of `monitoring/prometheus/` (approx. `<64 MiB` RAM, zero stack startup) for `check config` and `check rules`. Full live scrape verification requires starting `prometheus` (`512m`) alongside target services — exceeding current `2.44 GB` free host RAM if combined with the full backend stack.

---

## D. Organization eligibility

- Authoritative org and membership resolution flows strictly server-side: `OrchestratorScopeOwnershipClient` → `InternalOwnershipController` → `EnterpriseService`.
- Suspended organizations, revoked memberships, missing org context, and ambiguous org context **fail closed** (verified in `InternalOwnershipOrgResolveControllerTest`, `MemoryOwnershipContractsTest`, `SemanticMemoryPhase34SecurityTest`, `SemanticMemoryPhase399RemediationTest`).
- Organization selection cannot be overridden by client-supplied headers or untrusted request parameters.
- **No designated safe test organization identifier exists yet.** Per Phase 3.9.12 policy, no real user organization was selected and no fake org ID was invented. The user must supply the exact test organization identifier before Stage B.

---

## E. Canary configuration

### Architectural gap preventing safe one-organization canary today

Current semantic-memory feature flags are **global booleans only** (`orynx.memory.semantic.enabled`, `orynx.memory.semantic.indexer-enabled`, `orynx.ai.kernel.semantic-memory.enabled`). Neither `SemanticMemoryProperties`/`SemanticMemoryService`, `AiKernelService`, nor `EnterpriseService` currently enforces a **per-organization allowlist**. Turning on the current global flags would enable semantic memory for **every organization** — violating Phase 3.9.12's one-organization isolation requirement.

### Smallest required architectural change before Stage B

1. Add immutable server-side allowlist property in `memory-service`:
   - `orynx.memory.semantic.allowed-org-ref-ids` (`ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS`, default empty = fail-closed for all orgs).
   - Enforce inside `SemanticMemoryService` on enqueue, worker processing, search, reindex, and status (non-allowlisted orgs skip indexing / fail closed with zero vector inference).
2. Add matching immutable server-side allowlist property in `orchestrator-service`:
   - `orynx.ai.kernel.semantic-memory.allowed-org-ref-ids` (`ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS`, default empty = disabled for all orgs).
   - Enforce inside `AiKernelService` before calling `memory-service` semantic search.
3. No client-controlled override; no global mutable toggle.

### Proposed one-organization canary configuration (NOT applied; `.env` untouched)

| Property | Env Var | Proposed Canary Value | Notes |
|---|---|---|---|
| `orynx.memory.semantic.enabled` | `ORYNX_MEMORY_SEMANTIC_ENABLED` | `true` | Only after allowlist PR + approval |
| `orynx.memory.semantic.indexer-enabled` | `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED` | `true` | Bounded worker |
| `orynx.memory.semantic.allowed-org-ref-ids` *(required new)* | `ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS` | `<EXPLICIT_TEST_ORG_REF_ID>` | Exactly 1 org |
| `orynx.memory.semantic.embedding-provider` | `ORYNX_EMBED_PROVIDER` | `local` | Zero paid APIs |
| `orynx.memory.semantic.embedding-base-url` | `ORYNX_EMBED_BASE_URL` | `http://local-embedding-service:8087` | Exact allowlisted origin |
| `orynx.memory.semantic.embedding-local-allowed-origins` | `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS` | `http://local-embedding-service:8087` | Fail-closed allowlist |
| `orynx.memory.semantic.embedding-model` | `ORYNX_EMBED_MODEL` | `intfloat/multilingual-e5-small` | Verified local ONNX |
| `orynx.memory.semantic.vector-dimensions` | `ORYNX_EMBED_DIMENSIONS` | `384` | Matches Qdrant schema |
| `orynx.memory.semantic.distance` | `QDRANT_DISTANCE` | `Cosine` | Matches model norm |
| `orynx.memory.semantic.collection-name` | `QDRANT_COLLECTION_NAME` | `orynx_memories` | Versioned collection if model changes |
| `orynx.memory.semantic.embedding-timeout-ms` | `ORYNX_EMBED_TIMEOUT_MS` | `10000` | Bounded HTTP/1.1 |
| `orynx.memory.semantic.qdrant-timeout-ms` | `QDRANT_TIMEOUT_MS` | `5000` | Bounded HTTP/1.1, `Redirect.NEVER` |
| `orynx.memory.semantic.outbox-batch-size` | *(property)* | `8` (default `20`) | Conservative canary batch |
| `ORYNX_EMBED_MAX_CONCURRENCY` | `ORYNX_EMBED_MAX_CONCURRENCY` | `2` | Hard container semaphore |
| `ORYNX_EMBED_MAX_BATCH_SIZE` | `ORYNX_EMBED_MAX_BATCH_SIZE` | `8` | Hard container limit |
| `orynx.memory.semantic.outbox-max-attempts` | *(property)* | `5` | Transitions to `DEAD_LETTER` |
| `orynx.memory.semantic.outbox-lease-duration-ms` | `ORYNX_MEMORY_SEMANTIC_OUTBOX_LEASE_MS` | `60000` | Crash-recovery fencing |
| `orynx.ai.kernel.semantic-memory.enabled` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED` | `true` | Only after allowlist PR + approval |
| `orynx.ai.kernel.semantic-memory.allowed-org-ref-ids` *(required new)* | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS` | `<EXPLICIT_TEST_ORG_REF_ID>` | Exactly 1 org |
| `orynx.ai.kernel.semantic-memory.top-k` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_TOP_K` | `5` | Bounded retrieval |
| `orynx.ai.kernel.semantic-memory.max-context-chars` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MAX_CONTEXT_CHARS` | `4000` | Bounded prompt budget |
| `orynx.ai.kernel.semantic-memory.min-score` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MIN_SCORE` | `0.25` | Matches `memory-service` |

---

## F. Indexing safeguards

- **Prerequisite org fencing**: allowlist check required before enqueue and before worker claim/embed so non-canary orgs never enqueue or trigger inference.
- **Bounded work**: canary batch `8` (max `20` default, hard cap `100`), embedder `max_batch_size=8`, `max_concurrency=2`, HTTP `429` backpressure.
- **Transactional guarantees**: atomic PostgreSQL memory + outbox writes; `SKIP LOCKED` claims; `claim_generation` fencing rejects stale completions; at-least-once delivery (not claiming exactly-once).
- **Failure handling**: retryable errors use bounded backoff up to `5` attempts; non-retryable or exhausted entries move to `DEAD_LETTER` (Flyway `V4`) and are excluded from normal claims.
- **DELETE preservation**: deletion outbox events are preserved and remain processable when indexing is paused.
- **No bulk backfill**: no global reindex of existing memories; synthetic test-org records only.
- **Safe pause**: set `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false` (preserves pending outbox rows without purging).

---

## G. Retrieval safeguards

- Mandatory authenticated org context derived server-side; caller-supplied metadata never grants access.
- Every Qdrant search result is post-verified against authoritative PostgreSQL ownership, expiry, deletion, and membership state.
- Expired, deleted, suspended-org, and revoked-membership entries fail closed and are excluded.
- Prompt-injection protections preserved in `SemanticMemoryContextHelper`: `<untrusted_memory_data>` delimiters, secret redaction, bounded `4000`-char context budget, provenance retained.
- Retrieval failure degrades gracefully without fabricating context; ordinary mission execution continues.
- HITL requirements for sensitive external actions remain mandatory; semantic memory never grants action authorization.

---

## H. Success criteria

All proposed thresholds below are **provisional** (no formal production semantic-memory SLO exists yet), grounded in Phase 3.9.7/3.9.10 measurements and existing `alert-rules.yml` rules.

| Area | Metric(s) | Provisional Canary Criterion |
|---|---|---|
| Embedding readiness | `orynx_local_embed_model_ready` | `== 1` continuously |
| Embedding errors | `orynx_memory_embedding_errors_total` | `rate[5m] <= 0.1/s` (target `0` during synthetic test) |
| Embedding latency | `orynx_memory_embedding_latency_seconds_{sum,count}` | avg `<= 2.0s` |
| Embedding auth | `orynx_local_embed_auth_failures_total` | `0` unexpected failures |
| Qdrant errors | `orynx_memory_qdrant_errors_total` | `rate[5m] <= 0.05/s` (target `0`) |
| Qdrant latency | `orynx_memory_qdrant_latency_seconds_{sum,count}` | avg `<= 1.0s` |
| Outbox backlog | `orynx_memory_index_outbox_pending` | `<= 100` (expected `<10` during canary) |
| Outbox staleness | `orynx_memory_index_outbox_oldest_pending_age_seconds` | `<= 300s` |
| Outbox retries | `orynx_memory_index_retries_total` | `rate[5m] <= 0.2/s` |
| Outbox dead-letter | `orynx_memory_index_outbox_dead_letter` | `== 0` |
| Retrieval latency | `orynx_memory_semantic_search_latency_seconds_{sum,count}` | avg `<= 2.0s` |
| Retrieval errors | `orynx_memory_semantic_search_errors_total` | `rate[5m] <= 0.05/s` (target `0`) |
| Auth denials | `orynx_memory_semantic_auth_denials_total` | `< 20` per `5m` (expected only from intentional cross-org test) |
| Isolation | Functional test | Canary org succeeds; non-canary org disabled; cross-org/cross-tenant rejected |

---

## I. Rollback plan

1. **Retrieval rollback**: set `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false` (or remove canary org from `allowed-org-ref-ids`) and reload `orchestrator-service`. Ordinary mission execution continues; no stale semantic context returned.
2. **Indexing rollback**: set `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false` (or `ORYNX_MEMORY_SEMANTIC_ENABLED=false`) on `memory-service`. Stops new UPSERT processing while preserving pending outbox rows and required DELETE processing. Do **not** purge outbox records or delete authoritative PostgreSQL memories.
3. **Embedding provider failure**: pause indexing/retrieval. Do **not** fabricate embeddings. Do **not** fall back to paid `nvidia` provider (`ORYNX_EMBED_PROVIDER` remains `local` or `none`).
4. **Qdrant failure**: keep PostgreSQL authoritative; pending outbox rows remain durable and resume after Qdrant recovery.
5. **Immediate security rollback triggers**: disable canary immediately on any cross-org retrieval, auth bypass, ownership verification failure, unexpected credential exposure, or unauthorized indexing.
6. **Data rollback**: non-destructive only. Do **not** drop tables, wipe Qdrant collections, or automatically revert Flyway `V1`–`V4` migrations during routine rollback.

---

## J. Activation authorization

**Approval status:** `NOT RECEIVED`

| Dimension | Summary Requiring Explicit User Approval |
|---|---|
| Organization | Exact safe test `orgRefId` to allowlist (**not yet supplied**) |
| Feature flags | Enable `ORYNX_MEMORY_SEMANTIC_ENABLED=true`, `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=true`, `ORYNX_EMBED_PROVIDER=local`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=true`, plus new 1-org `allowed-org-ref-ids` allowlist |
| Services | Reload/restart `memory-service`, `orchestrator-service`; start `qdrant`, `local-embedding-service`, `prometheus` |
| Infrastructure & RAM | `qdrant` (`512m`) + `local-embedding-service` (`640m`) + `memory-service` (`512m`) + `orchestrator-service` + `prometheus` (`512m`) — **exceeds current `2.44 GB` free host RAM if full stack runs concurrently**; requires reduced subset or host RAM headroom |
| Monitoring | Run `promtool check config/rules` and confirm `memory-service:9100` & `local-embedding-service:8087` healthy + `12` semantic alerts loaded |
| Safety | Per-org allowlist implemented first; PG post-verification, HITL, redaction, and non-canary org exclusion verified |
| Rollback | Non-destructive flag disablement per Section I |
| Impact | Single synthetic test org only; all other organizations remain disabled |

---

## K. Actual activation evidence

`ACTIVATION NOT PERFORMED — AWAITING EXPLICIT AUTHORIZATION`

---

## L. Test evidence

| Suite / Check | Result | Notes |
|---|---|---|
| `services/local-embedding-service/tests/test_service.py` | **8 passed, 0 failed, 1 warning** (`0.96s`) | Ran with `PYTHONDONTWRITEBYTECODE=1` |
| `docker compose config --quiet` | **PASS** (exit `0`) | Static Compose validation |
| Prometheus & Alert-rule static YAML + metric cross-check | **PASS** (exit `0`) | `10` jobs in both configs; `12` semantic alert rules; `15` matched metrics |
| `memory-service` focused Maven suite (13 classes) | **55 run: 48 passed, 7 skipped, 0 failed, 0 errors** (`12.1s`) | Skipped: 6 `LocalEmbeddingProviderRealHttpIntegrationTest` + 1 `SemanticMemoryFullRealInfraE2ETest` (live-infra gated) |
| `orchestrator-service` focused Maven suite (6 classes) | **20 run: 20 passed, 0 skipped, 0 failed, 0 errors** (`9.8s`) | AI Kernel, context helper, memory client, ownership contracts, write-back |

---

## M. Git integrity

- Branch: `main`
- HEAD: `8b764392488006724396941e5aa26d460cf1e489`
- Tracked files modified: **none** (including the 5 tracked `.pyc` files)
- Untracked files added: `PHASE_3_9_12_CONTROLLED_SEMANTIC_MEMORY_CANARY.md`
- Commits / pushes made: **none**
- `.env` modified: **no**

---

## N. Final verdict

`PHASE 3.9.12 BLOCKED — MONITORING OR ORGANIZATION PREREQUISITE`
