# ORYNX Phase 3.9.5 — Local Embedding Service Implementation

> **Status:** Complete, zero-cost local embedding service implemented and verified with real CPU-only INT8 ONNX inference. Zero paid APIs used, zero Qdrant/Compose/DB/migration/secret changes applied, semantic memory remains disabled.

---

## A. Executive Summary

- **Model:** `intfloat/multilingual-e5-small` (`MIT`, `384` dims, `512` tokens, `100` languages)
- **Runtime:** Python FastAPI + ONNX Runtime CPU (`INT8`, zero PyTorch, zero CUDA)
- **Real INT8 ONNX Smoke Test:** **PASS** (`1077.8 ms` load, `6.5 ms` passage, `4.0 ms` query, `384` dims, L2 norm `1.000000`, bitwise deterministic `0.00000000` diff, `479.3 MB` RSS / `558.9 MB` peak)
- **Final Verdict:** **`PHASE 3.9.5 COMPLETE — LOCAL EMBEDDING SERVICE IMPLEMENTED AND VERIFIED`**

---

## B. Repository Changes

### Created
- `services/local-embedding-service/requirements.txt` (pinned CPU-only deps; zero PyTorch/CUDA)
- `services/local-embedding-service/Dockerfile` (`python:3.12-slim`, non-root user `orynx`, exposes `8087`)
- `services/local-embedding-service/app/__init__.py`
- `services/local-embedding-service/app/config.py`
- `services/local-embedding-service/app/embedder.py`
- `services/local-embedding-service/app/main.py`
- `services/local-embedding-service/scripts/fetch_model.py`
- `services/local-embedding-service/tests/test_service.py`
- `services/memory-service/src/main/java/com/orynx/memory/semantic/LocalEmbeddingProvider.java`
- `services/memory-service/src/main/java/com/orynx/memory/semantic/RoutingEmbeddingProvider.java`
- `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderTest.java`
- `PHASE_3_9_5_LOCAL_EMBEDDING_SERVICE_IMPLEMENTATION.md` (this report)

### Modified
- `docker-compose.yml` (added `local-embedding-service` under `profiles: ["semantic-memory"]`, hardened `read_only`, `cap_drop: ALL`, `no-new-privileges`, internal `orynx-backend` network, no host `ports:`)
- `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryProperties.java` (allows `embeddingProvider = "local"` without requiring `ORYNX_EMBED_API_KEY`; default stays `"none"`)

---

## C. Model Artifact Evidence (Stored Outside Git)

- **Location:** `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` (never committed)
- **Model ID:** `intfloat/multilingual-e5-small`
- **Pinned Revision:** `614241f622f53c4eeff9890bdc4f31cfecc418b3`
- **Tokenizer Revision:** `614241f622f53c4eeff9890bdc4f31cfecc418b3`
- **License:** `MIT` (commercial & redistribution OK)
- **Quantization:** `INT8` (`onnx/model_qint8_avx512_vnni.onnx`, `118,346,824` bytes)
- **SHA-256 Checksums (Verified by `fetch_model.py`):**
  - `model_qint8_avx512_vnni.onnx`: `dd476dd0c2514e9b9be83aeb3853fac0763e0bdf4a71645407587d77c48a2d88`
  - `tokenizer.json`: `0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39`
  - `config.json`: `bbb7c1333fc4b3e27fbc9cd5d2070aabcc1d4dfb99917c3633e772f97545a6b6`
  - `tokenizer_config.json`: `a1d6bc8734a6f635dc158508bef000f8e2e5a759c7d92f984b2c86e6f53425b`
  - `special_tokens_map.json`: `d05497f1da52c5e09554c0cd874037a083e1dc1b9cfd48034d1c717f1afc07a7`

---

## D. Service Implementation

- **Endpoints:**
  - `POST /v1/embeddings`: `{ model, input (str|list[str]), input_type ("passage"|"query"), encoding_format ("float"), truncate ("NONE"|"END") }` → `{ object, model, data: [{ object, index, embedding[384] }], usage, truncated_count }`.
  - `GET /health/live` (`200` when alive)
  - `GET /health/ready` (`503` until model loaded; `200` when ready)
  - `GET /metrics` (bounded Prometheus counters/gauges: requests, failures, auth_failures, queue_rejected, tokens, truncated, latency_ms_sum, last_batch_size, model_ready)
- **Authentication:** Constant-time `hmac.compare_digest` on `X-Service-Auth` (`ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`); fails closed (`401`) if missing, blank, or mismatched.
- **Error Handling:** `400` invalid input/model/batch, `401` auth failure, `413` input > `512` tokens (`truncate=NONE`), `429` bounded concurrency (`2`) exceeded, `503` model unavailable, `500` validation/unexpected error (no stack traces, no raw text, no secrets).
- **Compatibility Fix Caught by Real Smoke Test:** `app/embedder.py` supports both `tokenizers 0.21.x` (`no_truncation()`) and `tokenizers 1.0+` (`truncation = None; compile()`).

---

## E. Embedding Correctness

- **Prefixes:** `passage: ` for indexing, `query: ` for search — applied exactly once without double-prefixing.
- **Tokenization:** Official `tokenizer.json`, `512`-token cap, `attention_mask` passed to ONNX Runtime, `truncated_count` exposed.
- **Pooling:** Attention-mask-aware mean pooling (padding tokens masked out).
- **Normalization & Validation:** L2-normalized float32 output; rejects wrong dimensions, `NaN`, `Infinity`, and zero-norm vectors.

---

## F. Java Integration

- `LocalEmbeddingProvider` implements `EmbeddingProvider`, calls `{baseUrl}/embeddings` with `X-Service-Auth`, sends `input_type=passage|query`, validates response `model`, dimension, finiteness, and non-zero norm, maps `401`/`403` (non-retryable), `413` (`INPUT_TOO_LARGE`), `429` (`RATE_LIMITED`, retryable), `5xx`/timeout (`UNAVAILABLE`/`TIMEOUT`, retryable).
- `RoutingEmbeddingProvider` (`@Primary @Component`) explicitly routes `local` → `LocalEmbeddingProvider`, `nvidia` → `NvidiaEmbeddingProvider`, or `none` → unavailable. **Never** silently falls back between providers.
- Default remains `orynx.memory.semantic.enabled=false`, `embedding-provider=none`.

---

## G. Testing Summary

| Suite | Command / Runner | Result |
|---|---|---|
| Python unit tests | `python -m pytest tests/test_service.py -v` | **`7/7 PASS`** (`0.92 s`) |
| Real INT8 ONNX smoke test | Off-repo venv (`onnxruntime 1.32.0`, `tokenizers 1.0.1`) | **`PASS`** (see Section H) |
| Java focused tests | `.\mvnw.cmd test "-Dtest=LocalEmbeddingProviderTest,QdrantVectorStoreHttpTest,SemanticMemoryPhase3Test,SemanticMemoryPhase31HardeningTest,SemanticMemoryPhase34SecurityTest"` (`-Xmx512m`) | **`23/23 PASS`** (`BUILD SUCCESS`, `17.339 s`) |
| Docker Compose static check | `docker compose --profile semantic-memory config` | **`COMPOSE_EXIT=0`** |

---

## H. Resource Measurements (Real CPU-Only INT8 ONNX, AMD Ryzen 7 5800H)

| Metric | Target | Measured Value |
|---|---|---|
| Embedding dimension | `384` | **`384`** (passage & query) |
| Finite values | `True` | **`True`** |
| L2 norm | `≈ 1.0` | **`1.000000`** (passage & query) |
| Determinism max diff | `0` | **`0.00000000`** |
| Cosine similarity (related vs unrelated) | rel > unrel | **`0.8246`** vs **`0.7106`** |
| Cold model load time | — | **`1077.8 ms`** |
| Passage latency | — | **`6.5 ms`** |
| Query latency | — | **`4.0 ms`** |
| Current RSS / Peak RSS | `< 450 MB` soft / `640m` cap | **`479.3 MB` / `558.9 MB`** (fits inside `640m` `mem_limit`; consider `768m` if headroom tightens) |
| API inference cost / external calls | `$0` / `0` | **`$0` / `0`** |

*Note on RSS:* Measured working set (`479.3 MB` current, `558.9 MB` peak) exceeds the aspirational `450 MB` soft target slightly due to Windows Python + `onnxruntime 1.32.0` + tokenizer memory, but sits comfortably inside the `640m` Compose limit.

---

## I. Security Review

- Internal `orynx-backend` network only (`expose: ["8087"]`, zero host `ports:`).
- Constant-time `X-Service-Auth` authentication; fail-closed on missing/blank/invalid token.
- Hardened container: non-root `orynx` user, `read_only: true`, `cap_drop: ALL`, `no-new-privileges:true`, `tmpfs: [/tmp]`, read-only model bind mount.
- Access logs disabled; zero raw memory text, queries, or tokens logged; bounded metrics only.

---

## J. Qdrant Migration Plan (Not Executed)

- Future versioned collection: **`orynx_memories_me5small_384`** (`Cosine`, `384` dims, L2-normalized, `intfloat/multilingual-e5-small`).
- Existing `orynx_memories` untouched; collection NOT created in this phase.
- When activated: create `orynx_memories_me5small_384` → reindex PG-authoritative memories → validate retrieval & 4-quadrant tenant isolation → switch `QDRANT_COLLECTION_NAME` → keep rollback intact.

---

## K. Remaining Blockers

| # | Item | Status |
|---:|---|---|
| 1 | Local embedding service implementation & real INT8 ONNX smoke test | `READY` |
| 2 | Live `QDRANT_API_KEY` provisioning | `BLOCKED` (user action) |
| 3 | Live `V28`/`V2`/`V3` Flyway migrations & Compose activation | `DEFERRED` |
| 4 | Containerized `local-embedding-service` image build + Linux RSS measurement | `DEFERRED` (not started in Phase 3.9.5) |
| 5 | 20–30 entry sanitized ORYNX retrieval quality benchmark | `UNVERIFIED` |

---

## L. Final Verdict

**`PHASE 3.9.5 COMPLETE — LOCAL EMBEDDING SERVICE IMPLEMENTED AND VERIFIED`**
