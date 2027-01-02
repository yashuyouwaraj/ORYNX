# ORYNX Phase 3.9.3 — Nemotron 3.5 Embed 1B Provider Qualification

> **Status:** Qualification & design only. Zero live NVIDIA API calls made, zero credentials inspected or modified, zero source/config/Qdrant/runtime changes applied.

---

## A. Executive Summary

- **Evaluated Model:** `nvidia/nemotron-3.5-embed-1b` (hosted BF16 variant; NVFP4 downloadable)
- **Qualification Decision:** **`CONDITIONALLY QUALIFIED — TECHNICAL COMPATIBILITY VERIFIED, ACCOUNT ACCESS PENDING`**

Official NVIDIA documentation confirms that `nvidia/nemotron-3.5-embed-1b` is **technically drop-in compatible** with ORYNX's existing `NvidiaEmbeddingProvider` at its native **`2048`** output dimension:
- Endpoint: `POST https://integrate.api.nvidia.com/v1/embeddings`
- Input modes: `input_type=passage` (indexing) and `input_type=query` (search; text-only)
- Encoding & truncation: `encoding_format=float`; `truncate` supports `NONE` or `END` (`END` default; `START` not supported)
- Dynamic dimensions: any integer `128` through `2048` (shortened vectors are **automatically L2-normalized again** by the server)
- Hosted max length: `10,240` tokens (source model max context `32,768` tokens)

**Critical availability finding:** The official model page lists **`Free Endpoint: Not available`**, `Download Available: Available`, and describes the hosted endpoint as a **Preview API** (`$0.02 / 1M input tokens` serverless listing via OpenRouter/partner). Therefore, having working access to other NVIDIA catalog models does **not** prove account entitlement to `nvidia/nemotron-3.5-embed-1b`.

---

## B. Official NVIDIA Evidence Register

| # | Official Source Title | URL | Date / Updated | Key Details / Claims Supported |
|---:|---|---|---|---|
| 1 | `nemotron-3.5-embed-1b` Model Page | https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b | Published `2026-10-20` (~2 mo ago) | Model ID `nvidia/nemotron-3.5-embed-1b`; `Free Endpoint: Not available`; `Download Available: Available`; `38M` API calls/30d; Serverless `$0.02/1M input`. |
| 2 | `nemotron-3.5-embed-1b` API Reference (UI & OpenAPI 3.1.0) | https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b/apireference & https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b/apireference.md | N/A | `POST https://integrate.api.nvidia.com/v1/embeddings`; `input` schema `oneOf: [string, string[]]`; max `10240` tokens; `input_type` (`passage`/`query`); `modality` optional; `truncate` (`NONE`/`END`, default `END`); `dimensions` (`128..2048`, re-L2-normalized). |
| 3 | `nemotron-3.5-embed-1b` Model Card | https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b/modelcard | Release `10/20/2026` | BF16 served on hosted Preview API; NVFP4 downloadable; mean-pooled & **L2-normalized** `2048`-dim output; truncated vectors must be L2-normalized after truncation; source max context `32,768` tokens; commercial & non-commercial ready. |
| 4 | NVIDIA Docs — `nvidia-nemotron-3_5-embed-1b-infer` | https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3_5-embed-1b-infer | N/A | Mirrors OpenAPI contract: `encoding_format` (`float`/`base64`), `embedding_type` (default `float`), `START` truncation unsupported, `dimensions` `128..2048`. |
| 5 | NVIDIA Docs — `nvidia-nemotron-3_5-embed-1b` | https://docs.api.nvidia.com/nim/reference/nvidia-nemotron-3_5-embed-1b | N/A | Confirms BF16 Preview API, release `10/20/2026`, L2 normalization after pooling & truncation. |

---

## C. Model Qualification Matrix (`nvidia/nemotron-3.5-embed-1b`)

| Requirement | Evidence | Status |
|---|---|---|
| Exact model ID | `nvidia/nemotron-3.5-embed-1b` (Sources #1–#5) | `READY` (documentation-confirmed) |
| Hosted endpoint | `POST https://integrate.api.nvidia.com/v1/embeddings` — **Preview API**; `Free Endpoint: Not available` (Sources #1, #3) | `UNVERIFIED` (publicly hosted Preview API; free tier unavailable) |
| Account entitlement | No live credential inspection or API call performed; other catalog model access does not imply entitlement here | `BLOCKED — requires user verification` |
| Native dimension | `2048` dense float vector (Sources #2, #3, #4) | `READY` (documentation-confirmed) |
| Configurable dimensions | Any integer `128` through `2048` via optional `dimensions` param; omit for native `2048` (Sources #2, #4) | `READY` (documentation-confirmed) |
| Input modes | `input_type=passage` (index) & `input_type=query` (search, text-only); `modality` optional/inferred for text (Sources #2, #3) | `READY` (documentation-confirmed & implemented) |
| Truncation | `NONE` (error on over-limit) or `END` (default; drops tail). `START` is **unsupported** (Sources #2, #4) | `READY` (`NvidiaEmbeddingProvider` uses `NONE`, which is valid) |
| Normalization | Mean-pooled and **L2-normalized** server-side; shortened `dimensions` vectors are **re-L2-normalized** by the server (Sources #2, #3, #4). No client-side L2 norm required for native or server-shortened vectors. | `READY` (documentation-confirmed) |
| Maximum tokens | Hosted API: `10,240` tokens; source model weights: `32,768` tokens (Sources #2, #3) | `READY` (existing `8000`-char default safely under `10,240` tokens) |
| Rate limits | Not published as fixed public RPM/TPM/concurrency guarantees | `UNVERIFIED` |
| Lifecycle status | Released `10/20/2026`; active Preview API; commercial/non-commercial ready; no deprecation notice (Sources #1, #3) | `READY` |

---

## D. Existing Implementation Compatibility

Inspected: `EmbeddingProvider.java`, `NvidiaEmbeddingProvider.java`, `EmbeddingException.java`, `SemanticMemoryProperties.java`, `SemanticMemoryService.java`, `QdrantVectorStore.java`, `QdrantVectorStoreHttpTest.java`.

### Compatible As-Is (Zero Code Changes Required for Native `2048` Dims)
- **Endpoint**: `normalizeBaseUrl(embeddingBaseUrl) + "/embeddings"` → `https://integrate.api.nvidia.com/v1/embeddings`.
- **Auth**: `Authorization: Bearer <ORYNX_EMBED_API_KEY>` (never logged).
- **Model ID**: configured via `ORYNX_EMBED_MODEL` (`nvidia/nemotron-3.5-embed-1b`).
- **`input_type`**: `SemanticMemoryService` calls `embedPassage` (`passage`) on indexing and `embedQuery` (`query`) on search — matches contract.
- **`encoding_format`**: `"float"` — matches default.
- **`truncate`**: `"NONE"` — explicitly valid (`NONE` rejects over-limit cleanly instead of silently discarding content).
- **Input serialization (Phase 3.9.2 Obs A)**: OpenAPI 3.1.0 spec explicitly defines `input` as `oneOf: [string, string[]]`. Both scalar string and array are accepted by the spec; sending `List<String>` always remains a clean future normalization.
- **Response validation**: rejects empty body, count mismatch, missing vector, non-numeric, `NaN`/`Infinity`, and `DIMENSION_MISMATCH`.
- **Normalization**: server returns L2-normalized vectors for both native `2048` and server-shortened `dimensions`.

### Recommended Minimal Future Enhancements (Not Applied in Phase 3.9.3)
1. **Optional `dimensions` request parameter** (`NvidiaEmbeddingProvider.java`): Only needed if a shortened dimension (`128..2047`) is selected instead of native `2048`. If omitted, server always returns `2048`.
2. **Array-only `input` serialization** (`NvidiaEmbeddingProvider.java`): Always send `validated` (`List<String>`) to match curl/docs examples strictly.
3. **Bounded `429`/`5xx` backoff** (`NvidiaEmbeddingProvider.java`, Phase 3.9.2 Obs B): Add short jittered delay between retries (or rely solely on `memory_vector_outbox` exponential backoff by setting `embeddingMaxRetries=0` on `429`).

### Architecture & Security Invariants Preserved
PostgreSQL authoritative storage, transactional outbox, at-least-once delivery with deterministic UUIDv3 IDs, `claim_generation` + lease fencing, batch org authorization, PG post-verification, expiry/deletion enforcement, secret redaction, `<untrusted_memory_data>` prompt fencing, AI Kernel risk/HITL invariants, and bounded-cardinality metrics are all unaffected by model selection.

---

## E. Qdrant Migration Implications

- **Distance Metric**: `Cosine` (`QDRANT_DISTANCE=Cosine`). Because Nemotron 3.5 Embed 1B returns L2-normalized vectors (both at `2048` and server-shortened `dimensions`), cosine similarity is mathematically well-behaved and numerically stable (for unit vectors, cosine equals dot product).
- **No Mixing Across Models**: Even though both `nvidia/llama-nemotron-embed-1b-v2` and `nvidia/nemotron-3.5-embed-1b` output `2048`-dim vectors, their vector spaces are **incompatible**. Vectors from different models must **never** share a Qdrant collection.
- **Safe 7-Step Model Migration Strategy (Not Executed)**:
  1. Keep any existing collection untouched.
  2. Create a separately versioned collection (e.g., `orynx_memories_nemotron35_2048`).
  3. Record collection metadata: model ID, dimensions, normalization (`server-L2`), distance (`Cosine`).
  4. Re-embed PostgreSQL-authoritative memories via `POST /api/v1/memory/reindex`.
  5. Validate retrieval quality, recall, and tenant isolation (4-quadrant user/org checks).
  6. Switch `QDRANT_COLLECTION_NAME` only after validation passes.
  7. Retain the prior collection until rollback is no longer required.

---

## F. Old vs. New Candidate Comparison

| Property | Previous Candidate (`nvidia/llama-nemotron-embed-1b-v2`) | New Candidate (`nvidia/nemotron-3.5-embed-1b`) |
|---|---|---|
| Model ID | `nvidia/llama-nemotron-embed-1b-v2` | `nvidia/nemotron-3.5-embed-1b` |
| Hosted availability | Hosted on `build.nvidia.com` (`2/27/2026`) | Hosted **Preview API** (`Free Endpoint: Not available`); BF16/NVFP4 downloadable (`10/20/2026`) |
| Native dimensions | `2048` | `2048` |
| Configurable dimensions | Discrete Matryoshka: `384, 512, 768, 1024, 2048` | Continuous `128..2048` (re-L2-normalized by server) |
| Input modes | `passage` / `query` (text) | `passage` / `query` (text query; multimodal passage) |
| Maximum tokens | `8,192` | `10,240` hosted (`32,768` source model) |
| Truncation | `NONE`, `START`, `END` (`NONE` default) | `NONE`, `END` (`END` default; `START` unsupported) |
| Normalization | L2-normalized | Mean-pooled & L2-normalized (auto re-normalized when shortened) |
| Rate limits | `UNVERIFIED` | `UNVERIFIED` |
| Account entitlement | `UNVERIFIED` | `UNVERIFIED` (`Free Endpoint: Not available`) |
| Migration impact | New collection required vs any other model | New collection required vs any other model |

**Recommendation:**
- **Primary candidate if your NVIDIA account has hosted Preview API / serverless access:** `nvidia/nemotron-3.5-embed-1b` (`2048` native dims — newer, longer `10,240`-token hosted limit, continuous `128..2048` Matryoshka, active multimodal roadmap).
- **Fallback candidate if `Free Endpoint: Not available` blocks your account tier:** retain `nvidia/llama-nemotron-embed-1b-v2` (`2048` dims, `8,192` tokens, text-only GA).

---

## G. User Action Required (No Secrets Requested)

1. Open https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b while signed into your NVIDIA account.
2. Check the **hosted API / Prototype** panel (note the page lists `Free Endpoint: Not available`).
3. Confirm whether your account can select and invoke the hosted Preview API (or whether you have an active serverless/billing tier covering it).
4. Open https://build.nvidia.com/nvidia/nemotron-3_5-embed-1b/apireference and confirm the hosted `POST https://integrate.api.nvidia.com/v1/embeddings` endpoint appears available for your account.
5. Report back **only non-sensitive confirmation**: `YES`, `NO`, or `UNKNOWN` (plus preferred dimension, e.g., `2048`).

**Do NOT paste any API key, token, or `Authorization` header.**

---

## H. Future Test Plan (Before Implementation Acceptance)

| # | Test Case | Reuse Existing / New |
|---:|---|---|
| 1 | Passage embedding request (`input_type=passage`) | Reuse `QdrantVectorStoreHttpTest` |
| 2 | Query embedding request (`input_type=query`) | Reuse `QdrantVectorStoreHttpTest` |
| 3 | Exact model ID (`nvidia/nemotron-3.5-embed-1b`) | Reuse `QdrantVectorStoreHttpTest` |
| 4 | Truncation (`NONE` default; `END` if ever configured) | Reuse `QdrantVectorStoreHttpTest` |
| 5 | Dimension validation (`2048` exact match & mismatch reject) | Reuse `SemanticMemoryPhase3Test` |
| 6 | Finite float validation (`NaN`/`Infinity` reject) | Reuse `SemanticMemoryPhase3Test` |
| 7 | L2 normalization check (optional unit norm assertion `|‖v‖ - 1| < 1e-3`) | **New** small unit test |
| 8 | Input serialization (array-only `List<String>`) | Extend `QdrantVectorStoreHttpTest` |
| 9 | HTTP `401`/`403` non-retryable fail-closed | Reuse `SemanticMemoryPhase3Test` |
| 10 | HTTP `429` retry + backoff behavior | Extend `SemanticMemoryPhase3Test` |
| 11 | HTTP `5xx` retry behavior | Reuse `SemanticMemoryPhase3Test` |
| 12 | Timeout handling | Reuse `QdrantVectorStoreHttpTest` |
| 13 | Qdrant dimension mismatch (no destructive recreate) | Reuse `QdrantVectorStoreIntegrationTest` |
| 14 | Search/index model consistency | Reuse `SemanticMemoryCombinedInfraE2ETest` |

---

## I. Final Qualification Decision

**`CONDITIONALLY QUALIFIED — TECHNICAL COMPATIBILITY VERIFIED, ACCOUNT ACCESS PENDING`**
