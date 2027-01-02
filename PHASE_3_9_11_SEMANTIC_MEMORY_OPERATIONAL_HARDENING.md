# ORYNX Phase 3.9.11 — Semantic Memory Operational Hardening & Controlled Activation Preparation

> **Status:** All three remaining MEDIUM operational follow-ups from Phase 3.9.10 are resolved and verified via zero-infrastructure tests (`pytest` 8/8, `memory-service` 48/48, `orchestrator-service` 20/20) plus static Compose and Prometheus YAML validation. Normal ORYNX semantic memory feature flags remain disabled. Zero Docker containers started.

---

## A. Executive Summary

Phase 3.9.11 completed operational hardening and controlled-activation preparation for ORYNX semantic memory:

1. **MEDIUM-1 (Resolved):** Standardized the canonical container model path (`/models/multilingual-e5-small`), replaced the broken `./.model-cache/...` Compose default with the cross-platform `${ORYNX_LOCAL_EMBED_MODEL_DIR:-~/.orynx-model-cache/multilingual-e5-small}` (matching `fetch_model.py`, zero hardcoded usernames), and added pre-load directory/file/SHA-256 checksum validation in `OnnxLocalEmbedder.load()` (with zero runtime downloads).
2. **MEDIUM-2 (Resolved):** Completed Qdrant payload metadata with `embeddingModel` and optional authoritative `missionId` (derived from PG `mission.<id>` tag), added `"embeddingModel"` payload index (8 total), and added PostgreSQL post-search verification rejecting incompatible models and forged `missionId` values.
3. **MEDIUM-3 (Resolved):** Added bounded-cardinality operational metrics to `MemoryMetrics` (`qdrant.errors.total`, `semantic.search.latency`, `semantic.search.errors.total`, `semantic.auth_denials.total`, `index.outbox.pending`, `index.outbox.dead_letter`, `index.outbox.oldest_pending_age_seconds`), wired `local-embedding-service:8087` into both Prometheus scrape configs (`orynx-monitoring` internal network, zero public ports), and added 12 alert rules under `orynx_semantic_memory_alerts`.

- **Final Verdict:** **`PHASE 3.9.11 COMPLETE — OPERATIONAL HARDENING VERIFIED`**

---

## B. Preflight & Git Integrity

| Dimension | Value |
|---|---|
| Git Branch / HEAD | `main` @ `5721f7d053c58ac5eb6b413f30f3563ef5d138f0` |
| Pre-Existing Changes Preserved | `M QdrantVectorStore.java`, `?? SemanticMemoryFullRealInfraE2ETest.java`, `?? PHASE_3_9_10_COMBINED_SEMANTIC_MEMORY_E2E_VERIFICATION.md` |
| Host RAM (Free / Total) | `3.27 GB` / `13.86 GB` |
| Disk Free | `C:` `31.88 GB`, `D:` `56.96 GB`, `E:` `200.46 GB` |
| Docker Engine | `29.8.1`, **`0` running containers** |
| Semantic Flags (Defaults) | `ORYNX_MEMORY_SEMANTIC_ENABLED=false`, `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false`, `ORYNX_EMBED_PROVIDER=none`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false` |

---

## C. Model Directory Correction (`MEDIUM-1`)

- **Previous Mismatch:** `docker-compose.yml` defaulted `ORYNX_LOCAL_EMBED_MODEL_DIR` to `./.model-cache/multilingual-e5-small`, while `fetch_model.py` caches weights at `~/.orynx-model-cache/multilingual-e5-small`.
- **Canonical Container Path:** `/models/multilingual-e5-small` (explicitly parameterized via `ORYNX_EMBED_MODEL_DIR: ${ORYNX_EMBED_MODEL_DIR:-/models/multilingual-e5-small}`).
- **Host Mount:** `${ORYNX_LOCAL_EMBED_MODEL_DIR:-~/.orynx-model-cache/multilingual-e5-small}:/models/multilingual-e5-small:ro` (no hardcoded username, read-only).
- **Verified Model Artifact:** `intfloat/multilingual-e5-small` @ revision `614241f622f53c4eeff9890bdc4f31cfecc418b3`, `384` dimensions, `onnx_sha256 = dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88` (verified via `Get-FileHash`).
- **Pre-Load Hardening (`services/local-embedding-service/app/embedder.py`):** Validates directory existence, non-empty ONNX & tokenizer files, metadata match, and SHA-256 checksum **before** importing `onnxruntime`/`tokenizers`; never downloads at runtime.
- **Tests:** `pytest -q services/local-embedding-service/tests/test_service.py` → **`8 passed`** (covers default path, override, missing dir, missing file, bad checksum, zero download).

---

## D. Qdrant Payload Metadata (`MEDIUM-2`)

- **Added Fields (`SemanticMemoryService.buildNonSecretPayload`):**
  - `embeddingModel`: authoritative provider/entry model identifier (e.g., `intfloat/multilingual-e5-small`).
  - `missionId`: optional; extracted from authoritative PostgreSQL `tagsJson` entry matching `mission.<id>` (omitted safely when null).
- **Index Added (`QdrantVectorStore.ensurePayloadIndexes`):** `"embeddingModel": "keyword"` (8 total payload indexes; existing 7 preserved).
- **Security & Model Compatibility:**
  - `valueJson` and secrets are never written to Qdrant.
  - `searchForUser` excludes hits whose PG or Qdrant `embeddingModel` mismatches active `embeddingProvider.modelName()`.
  - `searchForUser` post-verifies `request.missionId()` against PostgreSQL `extractAuthoritativeMissionId(entry)` so forged Qdrant payload values cannot bypass authorization.
  - Changing the embedding model requires a **new versioned collection** (e.g., `orynx_memories_e5s_v1` → `orynx_memories_<model>_v2`); `ensureCollection` refuses destructive recreate on dim/distance mismatch.
- **Tests:** `SemanticMemoryPhase3911OperationalHardeningTest` (`4/4 PASS`), `QdrantVectorStoreHttpTest` (`7/7 PASS`), `SemanticMemoryPhase31HardeningTest` (`5/5 PASS`).

---

## E. Prometheus Scrape Configuration (`MEDIUM-3`)

| Job | Target | Path | Interval | Network / Exposure |
|---|---|---|---|---|
| `orynx-backend` (existing) | `memory-service:9100` | `/metrics` | `15s` | `orynx-monitoring` (internal only) |
| `local-embedding-service` (added) | `local-embedding-service:8087` | `/metrics` | `15s` | `orynx-monitoring` (internal only; zero `ports:`) |

- Qdrant operations are observed via `memory-service`'s `orynx_memory_qdrant_*` metrics (no public Qdrant port or API key in scrape labels).
- Updated both `monitoring/prometheus/prometheus.yml` and `monitoring/prometheus/prometheus.multi-execution.yml`.
- **Validation:** Static YAML parse (`pyyaml` `safe_load`) passed for all 3 Prometheus files (`PROM_YAML_OK`). Live alert firing is **not** claimed (Prometheus was not started; `promtool` is not installed on host).

---

## F. Alert Rules (`orynx_semantic_memory_alerts`)

| Alert | Actual Metric | Threshold / For | Severity |
|---|---|---|---|
| `SemanticEmbeddingFailureRateHigh` | `orynx_memory_embedding_errors_total` | `rate[5m] > 0.1` / `3m` | `warning` |
| `SemanticEmbeddingLatencyHigh` | `orynx_memory_embedding_latency_seconds_{sum,count}` | `avg > 2.0s` / `3m` | `warning` |
| `LocalEmbeddingModelNotReady` | `orynx_local_embed_model_ready` | `== 0` / `2m` | `critical` |
| `QdrantRequestFailuresDetected` | `orynx_memory_qdrant_errors_total` | `rate[5m] > 0.05` / `3m` | `warning` |
| `QdrantLatencyHigh` | `orynx_memory_qdrant_latency_seconds_{sum,count}` | `avg > 1.0s` / `3m` | `warning` |
| `SemanticOutboxBacklogHigh` | `orynx_memory_index_outbox_pending` | `> 100` / `5m` | `warning` |
| `SemanticOutboxOldestEventStale` | `orynx_memory_index_outbox_oldest_pending_age_seconds` | `> 300` / `5m` | `warning` |
| `SemanticOutboxDeadLetterDetected` | `orynx_memory_index_outbox_dead_letter` | `> 0` / `2m` | `critical` |
| `SemanticOutboxRetryRateElevated` | `orynx_memory_index_retries_total` | `rate[5m] > 0.2` / `3m` | `warning` |
| `SemanticSearchLatencyHigh` | `orynx_memory_semantic_search_latency_seconds_{sum,count}` | `avg > 2.0s` / `3m` | `warning` |
| `SemanticSearchErrorsElevated` | `orynx_memory_semantic_search_errors_total` | `rate[5m] > 0.05` / `3m` | `warning` |
| `SemanticAuthDenialSpike` | `orynx_memory_semantic_auth_denials_total` | `increase[5m] >= 20` / `2m` | `warning` |

All labels are bounded-cardinality (`operation`, `category`, `service`). Zero `userId`, `orgRefId`, `tenantId`, `missionId`, `memoryKey`, or `query` tags exist.

---

## G. Operational Health Contract

| Layer | Endpoint | Audience | Behavior |
|---|---|---|---|
| Liveness | `/actuator/health/liveness`, `/health/live` | Orchestrator / Docker | Process alive only (does not imply semantic readiness) |
| Readiness | `/actuator/health/readiness`, `/health/ready` | Orchestrator / Docker | Ready to serve traffic (`model_ready=1` for embedder) |
| Internal Global Status | `GET /api/v1/memory/internal/semantic/status` (`X-Service-Auth`) | Operators only | Global counts (`PENDING`, `PROCESSING`, `FAILED`, `DEAD_LETTER`, `COMPLETED`), provider/model/dims, Qdrant health |
| Tenant-Scoped Status | `GET /api/v1/memory/semantic/status?orgKey=&orgRefId=` (JWT) | Authenticated tenant | Strictly scoped to caller's authorized `orgRefId`; fails closed on missing/ambiguous/unauthorized org |

Never returns credentials, connection strings, or raw memory content.

---

## H. Controlled Activation Design (NOT Activated)

Global defaults stay disabled (`enabled=false`, `indexer=false`, `provider=none`, `ai.kernel=false`). No client-supplied flag or untrusted request parameter can enable semantic memory.

**Future Separately Authorized Activation Sequence:**
1. Confirm model cache exists at `~/.orynx-model-cache/multilingual-e5-small` (checksum verified).
2. Ensure Flyway V1–V4 applied on target DB (backup first).
3. Start `--profile semantic-memory` (`local-embedding-service` + `qdrant` with `QDRANT_API_KEY` + `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`).
4. Configure `memory-service` with:
   - `ORYNX_MEMORY_SEMANTIC_ENABLED=true`
   - `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=true`
   - `ORYNX_EMBED_PROVIDER=local`
   - `ORYNX_EMBED_BASE_URL=http://local-embedding-service:8087/v1`
   - `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS=http://local-embedding-service:8087`
   - `ORYNX_EMBED_MODEL=intfloat/multilingual-e5-small`
   - `ORYNX_EMBED_DIMENSIONS=384`
   - `QDRANT_URL=http://qdrant:6333`, `QDRANT_COLLECTION_NAME=orynx_memories_e5s_v1`, `QDRANT_DISTANCE=Cosine`
5. Restrict initial pilot traffic to an **explicitly authorized test organization** via admin policy; run bounded reindex for that org only (`POST /api/v1/memory/reindex?orgKey=<pilot-org>`).
6. Enable `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=true` on `orchestrator-service` only after verifying indexing/search metrics and alert quietness.

---

## I. Rollback Plan

- **Disable Retrieval:** Set `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false` (stops new AI Kernel retrieval; ordinary mission execution unaffected).
- **Disable Indexing:** Set `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false` and/or `ORYNX_MEMORY_SEMANTIC_ENABLED=false` (stops new `UPSERT` enqueue/claiming; preserves pending outbox rows and durably retains `DELETE` events for previously indexed rows).
- **Embedding Provider Failure:** Fails closed with `UNAVAILABLE`; zero fabricated vectors; zero silent fallback to NVIDIA.
- **Qdrant Failure:** PostgreSQL remains authoritative; outbox retains pending events for automatic recovery once Qdrant returns.
- **Data Integrity vs Schema Revert:** Never delete authoritative PG memory rows, drop Qdrant collections, or auto-revert Flyway V1–V4 as a rollback shortcut.

---

## J. Test Evidence

| Category | Suite / Check | Result |
|---|---|---|
| Unit tested (Python) | `services/local-embedding-service/tests/test_service.py` | **`8/8 PASS`** |
| Unit tested (Java `memory-service`) | `LocalEmbeddingProviderTest` (7), `QdrantVectorStoreHttpTest` (7), `SemanticMemoryPhase3Test` (3), `SemanticMemoryPhase31HardeningTest` (5), `SemanticMemoryPhase34SecurityTest` (4), `SemanticMemoryPhase399RemediationTest` (5), `SemanticMemoryPhase3911OperationalHardeningTest` (4), `MemoryVectorOutboxCrashRecoveryTest` (5), `SemanticMemoryEndToEndLifecycleTest` (2), `MemorySecurityTest` (4), `MemoryMetricsTest` (2) | **`48/48 PASS`** (7 env-gated skipped) |
| Unit tested (Java `orchestrator-service`) | `AiKernelSemanticMemoryIntegrationTest` (7), `SemanticMemoryContextHelperTest` (1), `InternalOwnershipOrgResolveControllerTest` (4), `MemoryOwnershipContractsTest` (3), `MemoryServiceClientTest` (3), `TaskMemoryWriteBackServiceTest` (2) | **`20/20 PASS`** |
| Static config validated | `docker compose config --quiet` (exit `0`), `pyyaml` parse of `prometheus.yml`, `prometheus.multi-execution.yml`, `alert-rules.yml` (`PROM_YAML_OK`) | **`PASS`** |
| Real HTTP tested | Phase 3.9.7 `LocalEmbeddingProviderRealHttpIntegrationTest` (prior phase; skipped on host here) | `6/6 PASS` (prior) |
| Real infrastructure tested | Phase 3.9.10 `SemanticMemoryFullRealInfraE2ETest` (prior phase; skipped on host here) | `8/8 PASS` (prior) |
| Deferred | Live Prometheus scraping / alert firing test (`promtool` absent; observability stack intentionally not started) | `DEFERRED` |

---

## K. Remaining Blockers

- **No CRITICAL, HIGH, or MEDIUM code/config blockers remain.**
- **Operational note:** Live Prometheus scrape/alert firing validation requires an explicitly authorized observability-profile run (`promtool` not installed on host).

---

## L. Activation Readiness Matrix

| Requirement | Status | Evidence | Remaining action |
|---|---|---|---|
| Canonical model dir & checksum check | `VERIFIED` | `docker-compose.yml`, `embedder.py`, `pytest` 8/8 | None |
| Qdrant `embeddingModel` & `missionId` payload | `VERIFIED` | `SemanticMemoryService.java`, `QdrantVectorStore.java`, unit tests | None |
| Prometheus scrape & alert config (static) | `VERIFIED` | `prometheus*.yml`, `alert-rules.yml`, `pyyaml` OK | Verify live scrape/firing on authorized activation |
| Live Prometheus alert firing | `IMPLEMENTED_NOT_RUNTIME_VERIFIED` | Observability stack intentionally not started | Run during authorized activation |
| Operational health contract | `VERIFIED` | Global internal vs tenant-scoped endpoints | None |
| Controlled activation & rollback plan | `VERIFIED` | Sections H & I, defaults verified `false`/`none` | Execute only under explicit authorization |
| Combined real PG17+Qdrant+ONNX E2E | `VERIFIED` | Phase 3.9.10 (`8/8 PASS`) | None |

---

## M. Git Integrity

- **Branch / HEAD:** `main` @ `5721f7d053c58ac5eb6b413f30f3563ef5d138f0` (unchanged)
- **Modified:**
  - `docker-compose.yml`
  - `monitoring/prometheus/prometheus.yml`
  - `monitoring/prometheus/prometheus.multi-execution.yml`
  - `monitoring/prometheus/rules/alert-rules.yml`
  - `services/local-embedding-service/app/embedder.py`
  - `services/local-embedding-service/tests/test_service.py`
  - `services/memory-service/src/main/java/com/orynx/memory/metrics/MemoryMetrics.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/MemoryVectorOutboxRepository.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/QdrantVectorStore.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryService.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/QdrantVectorStoreHttpTest.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase31HardeningTest.java`
- **Untracked:**
  - `PHASE_3_9_10_COMBINED_SEMANTIC_MEMORY_E2E_VERIFICATION.md`
  - `PHASE_3_9_11_SEMANTIC_MEMORY_OPERATIONAL_HARDENING.md`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryFullRealInfraE2ETest.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase3911OperationalHardeningTest.java`
- **Commits / pushes:** `NONE`

---

## N. Final Verdict

**`PHASE 3.9.11 COMPLETE — OPERATIONAL HARDENING VERIFIED`**
