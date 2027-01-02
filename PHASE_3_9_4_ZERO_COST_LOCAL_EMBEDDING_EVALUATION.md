# ORYNX Phase 3.9.4 — Zero-Cost Local Embedding Provider Evaluation

> **Permanent Constraint:** **ZERO PAID API COST — OPEN WEIGHTS — LOCAL INFERENCE — NO MANDATORY SUBSCRIPTION.**
>
> **Status:** Evaluation and architecture planning only. Zero model weights downloaded, zero inference executed, zero containers/services started, zero source/config/`.env`/Qdrant/migration changes applied.

---

## A. Executive Summary

- **Recommended Primary Model:** **`intfloat/multilingual-e5-small`** (`MIT` license, `384` dims, `100` languages, `512` tokens, ONNX Runtime INT8/FP32 CPU, **\$0** recurring cost)
- **Recommended Fallback Model:** **`BAAI/bge-small-en-v1.5`** (`MIT` license, `384` dims, English-only, `512` tokens, ONNX Runtime INT8/FP32 CPU, **\$0** recurring cost)
- **Deferred Upgrade Path (High-RAM / GPU):** **`BAAI/bge-m3`** (`MIT` license, `1024` dims, `100+` languages, `8192` tokens, dense + sparse + ColBERT) — excellent quality, but its `~2.27 GB` FP32 weights (`~1.0–2.5 GB` RSS) are too heavy to run permanently alongside the full ORYNX Compose stack on a `14 GB` laptop host.
- **Final Verdict:** **`PHASE 3.9.4 COMPLETE — ZERO-COST LOCAL MODEL SELECTED`**

---

## B. Hardware Assessment

### Verified Host Specifications (Measured Read-Only)
| Resource | Observed Value |
|---|---|
| Git Branch / HEAD | `main` @ `430f744f1dc1ca370438319c9a7ee3236da125ad` (clean) |
| CPU | `AMD Ryzen 7 5800H with Radeon Graphics` (`8` physical cores / `16` logical threads) |
| Total Host RAM | `14,188.1 MB` (`~13.86 GB`) |
| Current Free RAM (`0` containers running) | `3,344.6 MB` |
| Historical Free RAM (11–17 Compose services) | `~1,000–1,800 MB` |
| GPU (WMI reported) | `NVIDIA GeForce RTX 3070 Laptop GPU` (`AdapterRAM=4095 MB` WMI 32-bit cap; actual VRAM/CUDA-in-WSL2 pass-through **`UNVERIFIED`**) + `AMD Radeon Graphics` |
| Disk `D:` Free | `57.06 GB` |
| Docker Engine | `29.8.1` (`0` running containers; VM memory cap `6,859 MB` from Phase 3.8.1) |

### Key Hardware Constraint
Even with an RTX 3070 Laptop GPU present, **WSL2/Docker GPU pass-through is unverified**, and host RAM is only `~14 GB` total (`~1–3.3 GB` free under load). Therefore, the **primary architecture must be CPU-friendly, low-RAM ONNX Runtime (`< 640 MB` container `mem_limit`)** with zero mandatory GPU dependency.

---

## C. Model Comparison Matrix

| Model | Dimensions | Languages | Model Size (FP32 / INT8 est.) | CPU Inference | RAM Estimate (RSS) | License | Cost |
|---|---:|---|---|---|---|---|---|
| **`BAAI/bge-m3`** | `1024` | `100+` | `~2.27 GB` / `~570 MB` *(est.)* | Slow-Moderate | `~1.0–2.5 GB` *(est.)* | `MIT` (commercial OK) | **\$0** local |
| **`BAAI/bge-small-en-v1.5`** | `384` | English only | `~133 MB` / `~34 MB` *(est.)* | Very fast | `~180–300 MB` *(est.)* | `MIT` (commercial OK) | **\$0** local |
| **`intfloat/multilingual-e5-small`** | `384` | `100` | `~470 MB` / `~120 MB` *(est.)* | Fast | `~250–450 MB` *(est.)* | `MIT` (commercial OK) | **\$0** local |
| `nomic-ai/nomic-embed-text-v1.5` | `768` (Matryoshka `64–768`) | English-primary | `~550 MB` / `~140 MB` *(est.)* | Moderate | `~450–750 MB` *(est.)* | `Apache-2.0` (commercial OK) | **\$0** local |
| `sentence-transformers/all-MiniLM-L6-v2` | `384` | English only | `~90 MB` / `~23 MB` *(est.)* | Very fast | `~150–250 MB` *(est.)* | `Apache-2.0` (commercial OK) | **\$0** local |

*Verified vs. estimated:* Model IDs, dimensions, max sequence lengths, query/passage prefixes, and language counts are verified from official Hugging Face model cards (`huggingface.co/BAAI/bge-m3`, `huggingface.co/BAAI/bge-small-en-v1.5`, `huggingface.co/intfloat/multilingual-e5-small`, `huggingface.co/nomic-ai/nomic-embed-text-v1.5`, `huggingface.co/sentence-transformers/all-MiniLM-L6-v2`). Runtime RSS and INT8 quantized footprints are conservative engineering estimates (must be measured during future implementation).

---

## D. BGE-M3 Assessment (`BAAI/bge-m3`)

- **Strengths:** `1024` dense dimensions, `8192` token max sequence length, `100+` languages, unified dense + sparse lexical + ColBERT multi-vector retrieval, no query prefix required, `MIT` license (commercial/redistribution allowed with attribution).
- **Resource Implications:** `~568M` parameters (`~2.27 GB` FP32 download; `~570 MB` INT8 ONNX est.). Loading FP32 weights + PyTorch/ORT buffers consumes `~1.0–2.5 GB` RSS — **exceeds safe headroom** alongside ORYNX Compose (`~6.5 GB`) + Qdrant (`512 MB`) on a `14 GB` host.
- **Role:** **Deferred future upgrade** for a `>= 32 GB` RAM server or dedicated GPU container with verified CUDA pass-through.

---

## E. BGE-small-en-v1.5 Assessment (`BAAI/bge-small-en-v1.5`)

- **Strengths:** `384` dimensions, `512` token max length, `~33.4M` parameters (`~133 MB` FP32 / `~34 MB` INT8 est.), `~180–300 MB` RSS, `MIT` license, strong English MTEB quality for its size, very low CPU latency on Ryzen 7 5800H.
- **Query/Passage Contract:** Queries use prefix `"Represent this sentence for searching relevant passages: "`; passages use **no** prefix.
- **Limitations:** **English-only** — weaker on non-English memories/queries.
- **Role:** **Recommended fallback** if memory headroom tightens below `512 MB` for the embedding container or English-only indexing is acceptable.

---

## F. Primary & Fallback Selection

| Criterion (Priority Order) | `intfloat/multilingual-e5-small` (Primary) | `BAAI/bge-small-en-v1.5` (Fallback) |
|---|---|---|
| 1. Zero recurring API cost | **\$0** (local open weights) | **\$0** (local open weights) |
| 2. Local execution | Yes (ONNX Runtime CPU) | Yes (ONNX Runtime CPU) |
| 3. License | `MIT` (commercial OK) | `MIT` (commercial OK) |
| 4. Semantic retrieval quality | Strong (2-stage contrastive + MIRACL/MS MARCO) | Strong for English |
| 5. Multilingual capability | **`100` languages** (XLM-RoBERTa init) | English only |
| 6. Hardware fit (`14 GB` host) | `~250–450 MB` RSS (INT8 `~120 MB` weights) | `~180–300 MB` RSS (INT8 `~34 MB` weights) |
| 7. CPU latency (Ryzen 7 5800H) | Fast (12-layer MiniLM, `384` dims) | Very fast |
| 8. Operational simplicity | Standard `"query: "` / `"passage: "` prefixes + L2 norm | Standard query prefix + L2 norm |

**Why `multilingual-e5-small` wins over `all-MiniLM-L6-v2` and `nomic-embed-text-v1.5`:**
- Beats `all-MiniLM-L6-v2` (`256` tokens, English-only) with `512` tokens and `100` languages at `384` dims.
- Beats `nomic-embed-text-v1.5` (`768` dims, larger RAM, historical `trust_remote_code`) on RAM footprint and zero custom code risk while keeping multilingual coverage.

---

## G. Local Embedding Service Architecture

```text
ORYNX memory-service (Java 21)
        |
        v  EmbeddingProvider (existing interface — unchanged)
OpenAI-Compatible HTTP Client (existing /v1/embeddings contract)
        |
        v  internal network only (orynx-backend, X-Service-Auth)
local-embedding-service (Python FastAPI + ONNX Runtime INT8)
        |
        v  local mounted read-only model volume (no internet at runtime)
intfloat/multilingual-e5-small (384 dims, L2-normalized floats)
        |
        v
Qdrant v1.13.6 (Cosine, strict 384-dim validation)
```

### Runtime Stack Choice (Minimal Footprint)
- **FastAPI + Uvicorn + ONNX Runtime (`onnxruntime`) + `tokenizers`** (or `fastembed`) — avoids bundling `~2 GB` PyTorch wheels into the Docker image.
- **Endpoints:**
  - `POST /v1/embeddings`: accepts `{ model, input (string|string[]), input_type ("passage"|"query"), encoding_format ("float"), truncate ("NONE"|"END") }`.
    - Applies `"passage: "` prefix for indexing and `"query: "` prefix for search (`multilingual-e5-small`).
    - Returns OpenAI-compatible `{ data: [{ index, embedding: float[384] }], model, usage: { prompt_tokens, total_tokens } }`.
    - Mean-pools attention-masked token states and applies **L2 normalization** before returning.
  - `GET /health/live` (process alive) and `GET /health/ready` (model loaded & warmed).
- **Security:** Internal `orynx-backend` network only (`expose: ["8087"]`, no host `ports:`), `X-Service-Auth` header check, zero raw input/query logging, clear `503` when model unavailable, **never** fabricates placeholder vectors.
- **Integration Note:** Reuses ORYNX's existing `EmbeddingProvider` interface and `/v1/embeddings` HTTP contract (only adding a local provider identifier or pointing `ORYNX_EMBED_BASE_URL` at `http://local-embedding-service:8087/v1` with internal service auth in a future authorized implementation phase).

---

## H. Qdrant Migration Strategy

- **Never mix embeddings from different models** — even if two models share the same dimension.
- **Versioned Collection Naming:**
  - Primary: `orynx_memories_me5small_384` (`Cosine`, `384` dims, `L2-normalized`).
  - Fallback: `orynx_memories_bgesmall_384` (`Cosine`, `384` dims, `L2-normalized`).
  - Future upgrade (e.g., BGE-M3): `orynx_memories_bgem3_1024` (`Cosine`, `1024` dims).
- **Safe Rollout Steps (Future, Not Executed):**
  1. Create the new versioned collection with exact dimension & `Cosine` distance.
  2. Record model ID, dimension, normalization (`L2`), and distance metadata.
  3. Trigger `POST /api/v1/memory/reindex` against PostgreSQL-authoritative memories.
  4. Verify user/org filters, expiry, deletion, PG post-verification, and retrieval relevance.
  5. Switch `QDRANT_COLLECTION_NAME` to the new collection; retain any prior collection for rollback.

---

## I. Resource Budget (Conservative Estimates)

| Component | Container `mem_limit` | CPU Limit / Threads | Storage (est.) | Mode |
|---|---:|---|---|---|
| Existing core Compose (PG, Redis, Kafka, 7 Java services, FE) | `~6.0–6.8 GB` (WSL2 cap `6,859 MB`) | Existing | Existing | Always-on |
| `qdrant` (`v1.13.6`) | `512m` | `0.5` | `orynx_qdrant_data` | Profile `semantic-memory` |
| `local-embedding-service` (`multilingual-e5-small` INT8 ORT) | `512m`–`640m` | `1.0` (`OMP_NUM_THREADS=4`) | `~120 MB` weights + `~300 MB` image | Profile `semantic-memory` (on-demand) |
| **Incremental semantic-memory overhead** | **`~1.0–1.15 GB`** | **`1.5` CPU** | **`~420 MB` + vectors** | Opt-in profile |

### Operational Recommendations
- `OMP_NUM_THREADS=4`, `ORT_INTRA_OP_NUM_THREADS=4`, max inference concurrency `2`, batch size `8`, max input `512` tokens.
- Keep `local-embedding-service` and `qdrant` behind `--profile semantic-memory` so they run **on demand** and do not starve core services when semantic memory is disabled.
- Use **INT8 ONNX quantized weights** for CPU memory savings (verify retrieval recall against FP32 on the benchmark below).

---

## J. Testing Strategy (Future Implementation Phase)

1. Model loading & warm-up from local read-only volume (offline, no Hugging Face network access).
2. `GET /health/live` & `GET /health/ready` probes.
3. Passage embedding (`"passage: "` prefix applied).
4. Query embedding (`"query: "` prefix applied).
5. Exact output dimension (`384`) validation.
6. Finite float validation (`NaN`/`Infinity` rejected).
7. L2 normalization assertion (`|‖v‖₂ - 1.0| < 1e-3`).
8. Empty / whitespace input rejection (`400`).
9. Over-limit (`> 512` tokens) handling (`truncate=NONE` → `400` or `END`).
10. Batch input handling (up to batch size `8`).
11. CPU-only inference & latency measurement on Ryzen 7 5800H.
12. Concurrent request handling (`concurrency=2` bounded queue).
13. Timeout handling (`embeddingTimeoutMs`).
14. Model unavailable (`503`, zero fake vectors, outbox retries safely).
15. Qdrant `384`-dim `Cosine` collection creation & mismatch rejection.
16. Retrieval relevance benchmark: 20–30 sanitized ORYNX memory entries (runbooks, rollback policies, org rules, multilingual queries) measuring Hit@3 / MRR@5 (INT8 vs FP32 parity).
17. Four-quadrant tenant isolation + PG post-verification + expiry/deletion enforcement.
18. Log inspection confirming zero raw memory content, queries, or tokens logged.

---

## K. Outstanding Risks & Blockers

| # | Item | Classification | Notes |
|---:|---|---|---|
| 1 | Zero-cost primary & fallback model selected | `READY` | `intfloat/multilingual-e5-small` (`MIT`), fallback `BAAI/bge-small-en-v1.5` (`MIT`). |
| 2 | Live `local-embedding-service` implementation & INT8 ONNX export | `DEFERRED` | Requires separate authorized implementation phase. |
| 3 | Actual RSS, CPU latency & INT8 vs FP32 recall benchmark | `UNVERIFIED` | Must be measured after building local service. |
| 4 | WSL2/Docker GPU pass-through for RTX 3070 | `UNVERIFIED` | Not required for CPU ONNX primary architecture. |
| 5 | `QDRANT_API_KEY` provisioning & live `V28`/`V2`/`V3` migrations | `BLOCKED` | Separate user action & authorization before Gate B/C. |
| 6 | BGE-M3 (`1024` dims, `8192` tokens) deployment | `DEFERRED` | Reserved for future `>= 32 GB` RAM / GPU host. |

---

## L. Final Verdict

**`PHASE 3.9.4 COMPLETE — ZERO-COST LOCAL MODEL SELECTED`**
