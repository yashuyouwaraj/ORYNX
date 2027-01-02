# ORYNX Phase 3.9.2 — NVIDIA Embedding Provider Qualification

> **Status:** Qualification & research only. Zero live NVIDIA API calls made, zero credentials inspected or modified, zero source/config/runtime changes applied.

---

## A. Executive Summary

- **Candidate Model:** `nvidia/llama-nemotron-embed-1b-v2`
- **Qualification Decision:** **`CONDITIONALLY QUALIFIED`**
- **Final Verdict:** **`PHASE 3.9.2 PARTIAL — ACCOUNT ENTITLEMENT UNVERIFIED`**

Public technical compatibility is verified against official NVIDIA documentation: the model is hosted on `https://integrate.api.nvidia.com/v1/embeddings`, produces **`2048`** native dense float dimensions (Matryoshka dynamic sizes: `384, 512, 768, 1024, 2048`), supports up to `8192` tokens per model card, requires `input_type` (`passage` for indexing, `query` for search), and supports `encoding_format=float` and `truncate=NONE`.

Two items remain unverified/blocked without user action:
1. **`BLOCKED — NVIDIA ACCOUNT ENTITLEMENT REQUIRES USER VERIFICATION`** (chat-completion API keys do not imply embedding model access).
2. **`UNVERIFIED`** exact account-specific rate limits (RPM / TPM / concurrency).

Previous model `nvidia/nv-embedqa-e5-v5` is **NOT QUALIFIED** due to official deprecation notices (`08/24/2026` on NGC endpoint spec; `November 2026` in NeMo Retriever 1.14 release notes).

---

## B. Official Evidence Register

| # | Official Source Title | URL | Date / Updated | Key Details / Claims Supported |
|---:|---|---|---|---|
| 1 | `nvidia / llama-nemotron-embed-1b-v2` (Model Card) | https://docs.api.nvidia.com/nim/reference/nvidia-llama-nemotron-embed-1b-v2 | Released `2/27/2026`; updated ~5 mo ago | Hosted on `build.nvidia.com`; Llama 3.2 1B retriever; native dim `2048`; Matryoshka dims `384, 512, 768, 1024, 2048`; max seq `8192` tokens; 26 languages; commercial/non-commercial ready. |
| 2 | `nvidia/llama-nemotron-embed-1b-v2` Inference API Ref | https://docs.api.nvidia.com/nim/reference/nvidia-llama-nemotron-embed-1b-v2-infer | Updated ~5 mo ago | Endpoint `POST https://integrate.api.nvidia.com/v1/embeddings`; `input` (`string array`), `model`, required `input_type` (`passage`/`query`), `encoding_format` (`float`/`base64`), `truncate` (`NONE`/`START`/`END`). |
| 3 | NeMo Retriever Embedding NIM Support Matrix (v2.2) | https://docs.nvidia.com/nim/nemo-retriever/embedding/2.2/support-matrix.html | `2026-10-03` | Confirms `nvidia/llama-nemotron-embed-1b-v2`: `8192` max tokens, `2048` dim, dynamic embeddings = `yes`, `float`/`int8`/`uint8`/`binary`/`ubinary`. |
| 4 | NeMo Retriever Embedding NIM 1.14.0 Release Notes | https://docs.nvidia.com/nim/nemo-retriever/text-embedding/1.14.0/release-notes.html | `2026-09-30` | Official deprecation notice: `nv-embedqa-e5-v5` NIM deprecated in November 2026. |
| 5 | NGC Endpoint Spec — `nv-embedqa-e5-v5` | https://api.ngc.nvidia.com/v2/endpoints/qc69jvmznzxy/nv-embedqa-e5-v5/spec | N/A | Hosted endpoint deprecation notice: `08/24/2026` — transition to another model. |
| 6 | `nvidia/llama-3.2-nv-embedqa-1b-v2` Inference API Ref | https://docs.api.nvidia.com/nim/reference/nvidia-llama-3_2-nv-embedqa-1b-v2-infer | Updated ~5 mo ago | Hosted alternative; max length `512` tokens; requires `input_type` (`passage`/`query`). |

*Note on official fact vs. engineering inference:* All model IDs, dimensions, schemas, and deprecation dates above are official NVIDIA facts. The recommendation to send `input` strictly as a JSON array (`List<String>`) even for single items and to budget inputs conservatively to `8192` tokens (rather than the `32k` token note in the inference ref) are engineering safety inferences.

---

## C. Candidate Model Qualification Matrix (`nvidia/llama-nemotron-embed-1b-v2`)

| Requirement | Evidence | Status |
|---|---|---|
| Exact model ID | `nvidia/llama-nemotron-embed-1b-v2` (Sources #1, #2, #3) | `READY` (documentation-confirmed) |
| Availability | Hosted NVIDIA NIM on `build.nvidia.com` (`2/27/2026` release) and self-hostable NIM container (Sources #1, #3) | `READY` (publicly listed; account check pending) |
| Endpoint | `POST https://integrate.api.nvidia.com/v1/embeddings` (Source #2) | `READY` (documentation-confirmed) |
| Output dimensions | Native `2048` floats; Matryoshka dynamic sizes `384, 512, 768, 1024, 2048` (Sources #1, #3) | `READY` (documentation-confirmed) |
| Request schema | `model`, `input` (`string array`), `input_type` (`passage`/`query`), `encoding_format=float`, `truncate=NONE` (Source #2) | `READY` (documentation-confirmed; minor scalar-vs-array note in Section D) |
| Passage / query support | Mandatory `input_type=passage` (index) and `input_type=query` (search); omitting degrades accuracy sharply (Source #2) | `READY` (documentation-confirmed & implemented) |
| Maximum input size | Model card & support matrix state `8192` tokens (Sources #1, #3); API ref notes `32k` tokens (Source #2). Use `8192` conservatively. | `READY` (with `8192` conservative bound) |
| Rate limits | Public docs do not publish fixed RPM/TPM/concurrency guarantees for trial/account tiers. | `UNVERIFIED` |
| Lifecycle status | Generally available / commercial & non-commercial ready (`NVIDIA Open Model License Agreement` + `Llama 3.2 Community Model License`). No deprecation notice. | `READY` |
| Account entitlement | No live credential inspection or API call performed. | `BLOCKED — NVIDIA ACCOUNT ENTITLEMENT REQUIRES USER VERIFICATION` |

---

## D. Implementation Compatibility Audit

Files inspected: `EmbeddingProvider.java`, `NvidiaEmbeddingProvider.java`, `EmbeddingException.java`, `SemanticMemoryProperties.java`, `SemanticMemoryService.java`, `QdrantVectorStore.java`, `services/memory-service/src/main/resources/application.properties`, `QdrantVectorStoreHttpTest.java`.

### Verified Compliant Behavior
- Endpoint construction: `normalizeBaseUrl(properties.getEmbeddingBaseUrl()) + "/embeddings"` matches `https://integrate.api.nvidia.com/v1/embeddings`.
- Auth header: `Authorization: Bearer <ORYNX_EMBED_API_KEY>` (never logged or echoed in errors).
- `input_type`: `SemanticMemoryService` calls `embedPassage(...)` (`input_type=passage`) during outbox indexing and `embedQuery(...)` (`input_type=query`) during semantic search.
- `encoding_format`: fixed `"float"`.
- `truncate`: fixed `"NONE"` (fails closed rather than silently truncating).
- Response validation: rejects empty body, count mismatch, missing/empty `embedding`, non-numeric entries, `NaN`/`Infinity` (`Float.isFinite`), and dimension mismatch (`DIMENSION_MISMATCH`, non-retryable).
- Empty & oversized input validation: rejects blank strings and inputs `> embeddingMaxInputChars` (default `8000` chars, safely under `8192` tokens for typical English text).
- Error classification: `401`/`403`/`400` are non-retryable (`INVALID_RESPONSE`); `429` (`RATE_LIMITED`), `5xx` (`UNAVAILABLE`), `IOException`, and `HttpTimeoutException` are retryable. Failed indexing remains safely queued in `memory_vector_outbox` for exponential-backoff recovery.
- Secret safety: zero raw input text, query text, or API keys logged.

### Non-Blocking Observations (No Source Edits Applied in Phase 3.9.2)
1. **Scalar vs. array `input` field** (`NvidiaEmbeddingProvider.java`): When `validated.size() == 1`, the provider serializes `input` as a JSON string rather than a 1-element JSON array. While many OpenAI-compatible endpoints accept both, the official `nvidia-llama-nemotron-embed-1b-v2-infer` ref explicitly specifies `string array`. **Recommended small future patch:** always pass `validated` (`List<String>`).
2. **Immediate retry loop without sleep** (`NvidiaEmbeddingProvider.java`): Retries `429`/`5xx`/timeout up to `embeddingMaxRetries` (default `2`) immediately with no inter-attempt backoff (cross-tick exponential backoff is handled by `memory_vector_outbox`). **Recommended future enhancement:** add a short bounded jittered delay or set `embeddingMaxRetries=0` on `429` so outbox backoff owns rate-limit recovery.

### Prior Test Evidence (Mocks & Isolated Infra Only — Does Not Prove Live Entitlement)
- `QdrantVectorStoreHttpTest` (`7/7 PASS`): verified `input_type=passage|query`, `truncate=NONE`, Qdrant auth/fail-closed/Compose healthcheck.
- `SemanticMemoryCombinedInfraE2ETest` (`1/1 PASS`): verified full PG17 + Qdrant v1.13.6 pipeline using deterministic test provider.
- `orchestrator-service` AI Kernel tests (`22/22 PASS`).

---

## E. Qdrant Compatibility Matrix

| Model | Documented Dimensions | Request Compatibility | Qdrant Compatibility | Decision |
|---|---:|---|---|---|
| `nvidia/llama-nemotron-embed-1b-v2` | `2048` native (Matryoshka: `384, 512, 768, 1024, 2048`) | Matches `NvidiaEmbeddingProvider` (`input_type`, `truncate=NONE`, `encoding_format=float`) | Compatible (`Cosine` distance; `QdrantVectorStore` enforces exact dim match & refuses silent recreate) | **`CONDITIONALLY QUALIFIED`** |
| `nvidia/llama-3.2-nv-embedqa-1b-v2` | `2048` | Matches (`input_type`, `truncate=NONE`, `encoding_format=float`) | Compatible, but `512`-token limit is much tighter than `8192` | Secondary fallback only (account check still required) |
| `nvidia/nv-embedqa-e5-v5` | `1024` | Matches | Compatible technically, **deprecated** (`08/24/2026` NGC spec; `Nov 2026` NIM 1.14 release notes) | **`NOT QUALIFIED`** (lifecycle deprecation) |

### Dimension & Model Migration Implications
- Current defaults (`ORYNX_EMBED_PROVIDER=none`, `ORYNX_EMBED_MODEL=""`, `ORYNX_EMBED_DIMENSIONS=0`) keep semantic memory safely disabled.
- If a dimension other than `2048` (e.g., Matryoshka `1024`) is chosen **before** the Qdrant collection is created, simply set `ORYNX_EMBED_DIMENSIONS` to that exact integer; `QdrantVectorStore.ensureCollection` creates the collection once with that size.
- If the model or dimension is ever changed **after** vectors exist, **do not** recreate in place — create a new versioned collection (e.g., `orynx_memories_v2`), reindex in the background, validate, switch `QDRANT_COLLECTION_NAME`, and retain the old collection for rollback.

---

## F. User Action Required (No Secrets Requested)

To clear `BLOCKED — NVIDIA ACCOUNT ENTITLEMENT REQUIRES USER VERIFICATION`:
1. Open the NVIDIA API Catalog (`https://build.nvidia.com/`) while signed into your NVIDIA account.
2. Search for and open exact model ID **`nvidia/llama-nemotron-embed-1b-v2`**.
3. Check that the page displays a **hosted Serverless API / `integrate.api.nvidia.com/v1/embeddings`** option (not self-hosted-only) and shows no restriction/waitlist badge on your account.
4. Confirm whether your account/project has an active **embedding-capable** API key / credit allocation (never assume a chat-only key covers embeddings).
5. Report back **only non-sensitive confirmation**:
   - Entitlement: `YES` / `NO` / `UNKNOWN`
   - Selected model ID: e.g. `nvidia/llama-nemotron-embed-1b-v2`
   - Selected dimension: e.g. `2048` (or Matryoshka `1024`)
   - Visible rate-limit tier (if shown on the catalog page)

**Do NOT paste any API key, token, or `Authorization` header.**

---

## G. Recommended Next Step

1. User completes Section F entitlement check.
2. Optionally apply the tiny `NvidiaEmbeddingProvider` fix to always send `input` as a JSON array (`List<String>`) and let outbox backoff handle `429` delays.
3. Once entitlement + `QDRANT_API_KEY` are confirmed, proceed to **Gate A** (single authorized live embedding probe) before **Gate B** (Qdrant startup & `/dev/tcp` authenticated healthcheck verification).

---

## H. Final Verdict

**`PHASE 3.9.2 PARTIAL — ACCOUNT ENTITLEMENT UNVERIFIED`**
