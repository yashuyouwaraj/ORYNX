# ORYNX Phase 3.9 — Semantic Memory Activation Readiness & Embedding Provider Qualification

> **Status:** Read-only assessment & qualification only. Zero services started, zero migrations applied, zero credentials provisioned, zero configuration flags enabled, zero live NVIDIA API calls made.

---

## A. Executive Summary

### Verified Baseline
| Dimension | Observed Value |
|---|---|
| Git Branch | `main` |
| Git HEAD | `8a6da5a8f865f823b1e2020187b20ce82058d929` |
| Working Tree (at preflight) | Clean (`## main...origin/main`) |
| Host Free / Total RAM | `2659.3 MB` / `14188.1 MB` |
| Disk `D:` Free | `57.05 GB` |
| Docker Engine | Responsive (`Server=29.8.1`) |
| Running Containers | `0` |
| Recent Commits | `8a6da5a` (Phase 3.8 E2E), `f9b6c5e` (Phase 3.7 NVIDIA `input_type`), `1c20283` (Phase 3.4/3.5/3.6), `c4f1d4a` (Phase 3.1) |

### Prior Verified Evidence (Historical, Reused Without Re-running)
- **Phase 3.6.1** (isolated Testcontainers): `11/11 PASS` (`MemoryVectorOutboxPostgreSqlTest`, `MemoryServicePostgreSqlTest`, `MemoryBackfillMigrationIntegrationTest`, `MemoryRedisRevocationIntegrationTest`).
- **Phase 3.7** (real isolated `qdrant/qdrant:v1.13.6`): `1/1 PASS` (collection lifecycle, dims/distance fail-closed, 7 payload indexes & filters, auth, restart persistence).
- **Phase 3.8** (deterministic non-Docker E2E & regression): `memory-service` `37/37` non-Docker passed; `orchestrator-service` `22/22` passed; `frontend` `8/8` passed + `tsc --noEmit` exit `0`.
- **Phase 3.8.1** (combined real `postgres:17` `17.12` + real `qdrant/qdrant:v1.13.6` Spring Boot E2E): `1/1 PASS` (Flyway `V1`→`V3`, Hibernate `validate`, real native `claimDueBatch`, Qdrant upsert/search/delete).

### Major Blockers Preventing Activation Today
1. **NVIDIA embedding account entitlement** (`nvidia/llama-nemotron-embed-1b-v2`, `2048` dims) is **BLOCKED — requires user action** (cannot verify without live account entitlement / key).
2. **`QDRANT_API_KEY` secret provisioning** is **BLOCKED — requires user action** (not yet provisioned; required by fail-closed validation when enabled).
3. **`docker-compose.yml` Qdrant `/readyz` healthcheck** does not send the `api-key` header (defect documented in Section C; minimal fix proposed, not applied in Phase 3.9).
4. **Live database migrations (`V28` orchestrator, `V2`/`V3` memory-service)** and **live Compose deployment** have not been authorized or applied.

---

## B. NVIDIA Provider Qualification Matrix

Authoritative references inspected in Phase 3.7:
- [NVIDIA NV-EmbedQA-E5 v5 API Reference](https://docs.api.nvidia.com/nim/reference/nvidia-nv-embedqa-e5-v5-infer)
- [NVIDIA Llama 3.2 NV-EmbedQA 1B v2 API Reference](https://docs.api.nvidia.com/nim/reference/nvidia-llama-3_2-nv-embedqa-1b-v2-infer)
- [NeMo Retriever Embedding NIM Support Matrix](https://docs.nvidia.com/nim/nemo-retriever/embedding/2.2/support-matrix.html)
- [NGC Spec — `nv-embedqa-e5-v5`](https://api.ngc.nvidia.com/v2/endpoints/qc69jvmznzxy/nv-embedqa-e5-v5/spec) (notes deprecation date `08/24/2026` — do **not** adopt for new deployments)

| Requirement | Evidence | Status | Action required |
|---|---|---|---|
| Model identifier | Candidate `nvidia/llama-nemotron-embed-1b-v2` (listed in NeMo Retriever Support Matrix; `nv-embedqa-e5-v5` carries NGC deprecation notice `08/24/2026`). Repo default is blank `""` (`provider=none`). | `UNVERIFIED` (documentation-confirmed; not yet selected/account-verified) | User confirms exact model ID available on NVIDIA Build account before configuring `ORYNX_EMBED_MODEL`. |
| Endpoint | `https://integrate.api.nvidia.com/v1/embeddings` (`embeddingBaseUrl` default `https://integrate.api.nvidia.com/v1` + `/embeddings`). | `READY` (documentation-confirmed & implementation-confirmed) | Confirm no org-specific proxy or alternate endpoint is required. |
| Dimensions | Candidate native output: `2048` (`llama-nemotron-embed-1b-v2` supports dynamic reduced dimensions). Repo default is `0` (unset). `NvidiaEmbeddingProvider` rejects mismatched lengths and non-finite values; `QdrantVectorStore` refuses dimension/distance mismatch without recreating collections. | `UNVERIFIED` (documentation-confirmed for candidate; final value depends on chosen model) | Set `ORYNX_EMBED_DIMENSIONS` to the exact model output dimension before creating the Qdrant collection. |
| Request format | `NvidiaEmbeddingProvider` sends `POST /embeddings` with `Authorization: Bearer <key>`, `model`, `input`, `input_type` (`passage` for indexing, `query` for search), `encoding_format: "float"`, `truncate: "NONE"`. Verified by `QdrantVectorStoreHttpTest` (`6/6 PASS`). | `READY` (documentation-confirmed & implementation-confirmed) | Confirm chosen model accepts `input_type` and `truncate=NONE` during Gate A single-probe test. |
| Account entitlement | No live NVIDIA API call performed; chat-completion API keys do not automatically grant embedding model access. | `BLOCKED — requires user action` | User verifies embedding entitlement for the chosen model ID on their NVIDIA Build account and provisions `ORYNX_EMBED_API_KEY`. |
| Rate limits | Account- and tier-dependent; not published as a fixed guarantee in inspected specs. Implementation retries HTTP `429` / `5xx` / timeout with bounded `embeddingMaxRetries` (default `2`). | `UNVERIFIED` | Observe actual HTTP headers/limits during Gate A controlled probe; tune `ORYNX_EMBED_MAX_RETRIES` and `outboxPollIntervalMs` if needed. |

### Compatibility & Model-Upgrade Guarantee
- `NvidiaEmbeddingProvider` validates exact dimension match (`emb.size() != expectedDims` → `EmbeddingException(DIMENSION_MISMATCH, false)`), numeric values, and `Float.isFinite(v)`.
- `QdrantVectorStore.ensureCollection(...)` validates existing collection `size` and `distance` and throws `EmbeddingException` on mismatch without recreating or deleting data.
- Indexing calls `embedPassage(...)`; search calls `embedQuery(...)` — both share the same configured `embeddingModel` and `vectorDimensions`.
- Future model or dimension changes **must** use a new versioned collection (e.g., `orynx_memories_v2`), background reindex, verification, and config/alias swap — never in-place destructive recreation.

---

## C. Qdrant Security Matrix

| Control | Current Evidence | Status |
|---|---|---|
| Mandatory API key when enabled | `SemanticMemoryProperties.validateConfiguration()` throws `IllegalStateException("QDRANT_API_KEY is required when semantic memory is enabled")` when `qdrantApiKey` is null or blank. | `READY` |
| API-key header | `QdrantVectorStore.send(...)` attaches `api-key: <key>` on every request (including `/readyz`, collection check/create, index, upsert, search, delete). | `READY` |
| Fail-closed on auth/server errors | `ensureCollection(...)` fails fast on any HTTP status other than `200`/`404` (`401`/`403`/`500` issue zero `PUT` requests). Verified on mock HTTP (`6/6 PASS`) and real `qdrant/qdrant:v1.13.6` (`wrong-key` → `HTTP 401`). | `READY` |
| Secret logging / metrics / exceptions | API key is never logged, never included in exception messages, and never attached to Micrometer tags or tracing attributes. | `READY` |
| Network exposure | `docker-compose.yml` uses `expose: ["6333"]` on internal `orynx-backend` network only (no host `ports:` mapping). | `READY` |
| Persistence & resources | Volume `orynx_qdrant_data:/qdrant/storage`, pinned `qdrant/qdrant:v1.13.6`, `mem_limit: 512m`, `cpus: 0.5`, `QDRANT__TELEMETRY_DISABLED: "true"`. Restart persistence verified against isolated `@TempDir` in Phase 3.7. | `READY` |
| Compose `/readyz` healthcheck | **DEFECT DOCUMENTED (not modified in Phase 3.9):** `docker-compose.yml:502` runs `wget -q -O /dev/null http://127.0.0.1:6333/readyz \|\| exit 1` **without** the `api-key` header. Official Qdrant v1.13 `/readyz` docs specify `api-key` header authentication when API key enforcement is active. | `BLOCKED — requires fix before Gate B` |
| Live `QDRANT_API_KEY` provisioning | Not yet generated or stored in environment/secret manager. | `BLOCKED — requires user action` |

### Proposed Minimal Healthcheck Fix (For Gate B — Not Applied Yet)
In `docker-compose.yml:502`:
```yaml
    healthcheck:
      test: [ "CMD-SHELL", "wget -q -O /dev/null --header=\"api-key: $$QDRANT__SERVICE__API_KEY\" http://127.0.0.1:6333/readyz || exit 1" ]
```
*(Verify `wget` flag support inside `qdrant/qdrant:v1.13.6` during Gate B before relying on it in production.)*

### Safe Future `QDRANT_API_KEY` Provisioning Procedure
1. Generate a cryptographically secure random key (e.g., 32+ bytes hex/base64url) in an interactive shell without echoing it to logs or chat transcripts.
2. Store it strictly outside Git (approved local `.env` or secret manager) as `QDRANT_API_KEY`.
3. Ensure the exact same value is passed to both `qdrant` (`QDRANT__SERVICE__API_KEY`) and `memory-service` (`QDRANT_API_KEY`).
4. Verify authenticated access using HTTP status code only (e.g., expect `200` with header, `401` without header) — never print the key.

---

## D. Migration Readiness Matrix

| Order | Service | Migration File | Flyway History Table | Prior Live State | Additive / Safety Notes | Status |
|---:|---|---|---|---|---|---|
| 1 | `orchestrator-service` | `V28__add_authoritative_org_ownership.sql` | `flyway_schema_history_orchestrator` | `V27` (historical; not re-queried while DB stopped) | Adds nullable `org_ref_id` FK (`ON DELETE RESTRICT`) to `workflows` and `missions`, partial indexes, and immutability triggers (`prevent_org_ref_id_mutation()`). Zero speculative backfill of historical rows. | `READY` (isolated PG17 verified in Phase 2) |
| 2 | `memory-service` | `V2__add_semantic_memory_index_outbox.sql` | `flyway_schema_history_memory` | `V1` (historical; not re-queried while DB stopped) | Adds nullable/defaulted embedding metadata columns on `memory_service_entries`, check constraint `chk_memory_svc_embed_status`, partial index, and `memory_vector_outbox` table + indexes. | `READY` (isolated PG17 verified in Phases 3.6.1 & 3.8.1) |
| 3 | `memory-service` | `V3__add_memory_vector_outbox_leases.sql` | `flyway_schema_history_memory` | `V1` | Adds nullable `claimed_by`, `claimed_at`, `lease_expires_at`, defaulted `claim_generation BIGINT NOT NULL DEFAULT 0`, and partial index `idx_mem_vec_outbox_processing_lease`. | `READY` (isolated PG17 verified in Phases 3.6.1 & 3.8.1) |

### Service Ownership Independence
- `orchestrator-service` owns `flyway_schema_history_orchestrator` (`V28`).
- `memory-service` owns `flyway_schema_history_memory` (`V2`, `V3`).
- `V2` and `V3` have no foreign-key dependency on `V28`; applying `V28` first ensures authoritative `org_ref_id` ownership is live on workflows/missions before semantic memory propagates org ownership across services.

### Pre-Migration Checklist
- [ ] Confirm fresh PostgreSQL backup and verified restore test exist.
- [ ] Record live `flyway_schema_history_orchestrator` and `flyway_schema_history_memory` rows before starting migrations.
- [ ] Confirm `spring.jpa.hibernate.ddl-auto=validate` remains enabled.
- [ ] Confirm zero destructive DDL / no speculative historical backfill in `V28`, `V2`, `V3`.
- [ ] Confirm adequate host RAM before starting Compose services.

### Post-Migration Verification Checklist
- [ ] `flyway_schema_history_orchestrator` shows `V28` `success=true`.
- [ ] `flyway_schema_history_memory` shows `V2` and `V3` `success=true`.
- [ ] `orchestrator-service` and `memory-service` readiness probes return `UP` with Hibernate schema validation passing.
- [ ] Existing historical workflows/missions retain `org_ref_id = NULL` (no invented ownership).
- [ ] Existing memory CRUD works cleanly with semantic flags still `false`.

---

## E. Runtime Configuration Matrix

Verified verbatim from `services/memory-service/src/main/resources/application.properties` and `services/orchestrator-service/src/main/resources/application.properties`:

| Property Name | Env Var | Default | Safe When Disabled / Missing Deps? |
|---|---|---|---|
| `orynx.memory.semantic.enabled` | `ORYNX_MEMORY_SEMANTIC_ENABLED` | `false` | Yes — master opt-in flag; validation returns early. |
| `orynx.memory.semantic.indexer-enabled` | `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED` | `false` | Yes — scheduler bean not created unless `true`; fails startup if `enabled=false`. |
| `orynx.memory.semantic.qdrant-url` | `QDRANT_URL` | `http://qdrant:6333` | Yes — validated only when enabled. |
| `orynx.memory.semantic.qdrant-api-key` | `QDRANT_API_KEY` | `""` | Yes — blank rejected when enabled (`IllegalStateException`). |
| `orynx.memory.semantic.collection-name` | `QDRANT_COLLECTION_NAME` | `orynx_memories` | Yes — required non-blank when enabled. |
| `orynx.memory.semantic.distance` | `QDRANT_DISTANCE` | `Cosine` | Yes — restricted to `Cosine`/`Dot`/`Euclid`. |
| `orynx.memory.semantic.qdrant-timeout-ms` | `QDRANT_TIMEOUT_MS` | `5000` | Yes — bounded in client. |
| `orynx.memory.semantic.embedding-provider` | `ORYNX_EMBED_PROVIDER` | `none` | Yes — `none` disables live embeddings cleanly. |
| `orynx.memory.semantic.embedding-base-url` | `ORYNX_EMBED_BASE_URL` | `https://integrate.api.nvidia.com/v1` | Yes — validated when `provider=nvidia`. |
| `orynx.memory.semantic.embedding-api-key` | `ORYNX_EMBED_API_KEY` | `""` | Yes — required when `provider=nvidia` and enabled. |
| `orynx.memory.semantic.embedding-model` | `ORYNX_EMBED_MODEL` | `""` | Yes — required when `provider=nvidia` and enabled. |
| `orynx.memory.semantic.vector-dimensions` | `ORYNX_EMBED_DIMENSIONS` | `0` | Yes — must be `> 0` when `provider=nvidia` and enabled. |
| `orynx.memory.semantic.embedding-timeout-ms` | `ORYNX_EMBED_TIMEOUT_MS` | `10000` | Yes — bounded. |
| `orynx.memory.semantic.embedding-max-retries` | `ORYNX_EMBED_MAX_RETRIES` | `2` | Yes — bounded `0..5`. |
| `orynx.memory.semantic.embedding-max-input-chars` | `ORYNX_EMBED_MAX_INPUT_CHARS` | `8000` | Yes — rejects oversized input (`INPUT_TOO_LARGE`). |
| `orynx.memory.semantic.default-top-k` | `ORYNX_MEMORY_SEMANTIC_DEFAULT_TOP_K` | `10` | Yes. |
| `orynx.memory.semantic.max-top-k` | `ORYNX_MEMORY_SEMANTIC_MAX_TOP_K` | `50` | Yes. |
| `orynx.memory.semantic.min-score` | `ORYNX_MEMORY_SEMANTIC_MIN_SCORE` | `0.25` | Yes. |
| `orynx.memory.semantic.outbox-lease-duration-ms` | `ORYNX_MEMORY_SEMANTIC_OUTBOX_LEASE_MS` | `60000` | Yes — must be `>= 1000`. |
| `orynx.memory.semantic.worker-id` | `ORYNX_MEMORY_SEMANTIC_WORKER_ID` | `""` | Yes. |
| `orynx.ai.kernel.semantic-memory.enabled` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED` | `false` | Yes — zero memory RPCs when `false`. |
| `orynx.ai.kernel.semantic-memory.top-k` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_TOP_K` | `5` | Yes — bounded `1..50`. |
| `orynx.ai.kernel.semantic-memory.max-context-chars` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MAX_CONTEXT_CHARS` | `4000` | Yes — bounded `128..16000`. |
| `orynx.ai.kernel.semantic-memory.min-score` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MIN_SCORE` | `0.25` | Yes — bounded `-1..1`. |

### Governance & Degradation Guarantees
- All flags default to `false` / `none` / `0`. Enabling `indexer-enabled=true` without `enabled=true` fails startup fast.
- Missing provider or Qdrant unavailability returns unavailable/error safely on search; AI Kernel degrades gracefully with bounded counters.
- `UnauthorizedException` (cross-org, suspended org, revoked membership, missing auth) is **always propagated** — never swallowed as degradation.
- Retrieved memory is wrapped in `<untrusted_memory_data>` with secret redaction & injection filtering and **never** alters `riskLevel`, `requiresHumanApproval`, `stage`, or `authorizesSensitiveOperations` (`false`).

---

## F. Deployment & Activation Sequence (Not Executed)

### Gate A — Provider Qualification
- Confirm model ID (`nvidia/llama-nemotron-embed-1b-v2` or approved replacement), exact output dimensions, endpoint compatibility, and account embedding entitlement.
- Document secret-provisioning path for `ORYNX_EMBED_API_KEY`.

### Gate B — Qdrant Readiness
- User provisions `QDRANT_API_KEY` securely outside Git.
- Apply minimal `docker-compose.yml:502` `/readyz` healthcheck header fix (separate authorized commit).
- Confirm internal-only `orynx-backend` exposure, `orynx_qdrant_data` volume, and host RAM headroom (`~512 MB` for Qdrant + core Compose RAM).

### Gate C — Migration Readiness
- Verify fresh PostgreSQL backup + restore test.
- Review `V28`, `V2`, `V3` and confirm migration order (`V28` → `V2` → `V3`).

### Gate D — Ordered Activation Steps
1. Deploy `orchestrator-service` with `V28` (`flyway_schema_history_orchestrator`).
2. Verify authoritative organization ownership on workflows/missions.
3. Start `qdrant` via `--profile semantic-memory` with provisioned `QDRANT_API_KEY`.
4. Verify Qdrant authenticated `/readyz`, collection absence/creation, and persistence.
5. Deploy `memory-service` with `V2`/`V3` (`flyway_schema_history_memory`).
6. Keep `ORYNX_MEMORY_SEMANTIC_ENABLED=false`, `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false`.
7. Verify existing memory CRUD and snapshot endpoints.
8. Verify outbox rows remain safely queued (`PENDING`) while indexer is disabled.
9. Configure verified embedding provider (`ORYNX_EMBED_PROVIDER=nvidia`, `ORYNX_EMBED_MODEL`, `ORYNX_EMBED_DIMENSIONS`, `ORYNX_EMBED_API_KEY`) and run 1 controlled probe.
10. Enable semantic retrieval (`ORYNX_MEMORY_SEMANTIC_ENABLED=true`) in a separately authorized step.
11. Enable indexer (`ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=true`) in a separately authorized step; monitor first small batch.
12. Run controlled smoke tests (user-scoped, org-scoped, cross-org denial, delete, expiry).
13. Enable `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=true`, run governed mission tests, monitor metrics & HITL invariants.

---

## G. Rollback and Recovery Plan

### Reversible Actions
| Component | Rollback Action | Data Preserved? |
|---|---|---|
| AI Kernel semantic context | Set `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED=false`, recreate `orchestrator-service` | Yes |
| Outbox indexer | Set `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED=false`, recreate `memory-service` | Yes (`PENDING`/`FAILED` rows remain intact) |
| Semantic retrieval | Set `ORYNX_MEMORY_SEMANTIC_ENABLED=false`, recreate `memory-service` | Yes |
| Embedding provider config | Reset `ORYNX_EMBED_PROVIDER=none`, unset model/dims | Yes |
| App images | Restore prior tagged `orchestrator-service` / `memory-service` images | Yes |
| Qdrant container | Stop `qdrant` container (do **not** remove `orynx_qdrant_data`) | Yes |

### Non-Reversible / Forward-Recovery Rules
- **Do NOT delete** PostgreSQL data, `memory_vector_outbox` rows, or `orynx_qdrant_data` persistent volume.
- **Do NOT delete or edit** applied rows in `flyway_schema_history_orchestrator` or `flyway_schema_history_memory` — additive schema changes stay in place safely with flags disabled.
- **Do NOT silently recreate** an incompatible Qdrant collection; use a new versioned collection and forward reindex.
- **Delivery guarantee:** Outbox processing is **at-least-once** with deterministic UUIDv3 point IDs and `claim_generation` fencing (never claim exactly-once).
- **Failed / exhausted outbox rows:** Investigate `last_error`, fix provider/Qdrant cause, then explicitly reset `status='PENDING', attempts=0` for targeted rows only after review.

---

## H. Observability Gaps & Recommendations

### Existing Verified Metrics (Bounded Labels Only)
- **Memory-service (`MemoryMetrics.java`):**
  - `orynx.memory.operations.total{operation, outcome}`
  - `orynx.memory.operation.duration{operation}`
  - `orynx.memory.snapshot.entries`
  - `orynx.memory.embedding.latency{operation}`
  - `orynx.memory.embedding.errors.total{operation, category}`
  - `orynx.memory.qdrant.latency{operation}`
  - `orynx.memory.semantic.search.results`
  - `orynx.memory.index.outbox.total{outcome, operation}`
  - `orynx.memory.index.retries.total`
  - `orynx.memory.index.expired_leases_recovered.total`
  - `orynx.memory.index.last_success_timestamp_seconds` (gauge)
  - `claim_conflicts`, `stale_finalizations_rejected`
- **Orchestrator-service (`AiKernelService.java`):**
  - `orynx.ai.kernel.semantic_memory.retrievals.total{outcome=hit|empty|degraded|auth_denied}`
  - `orynx.ai.kernel.semantic_memory.context_additions.total`
  - `orynx.ai.kernel.semantic_memory.budget_truncations.total`
  - `orynx.ai.kernel.semantic_memory.graceful_degradations.total`
- Zero high-cardinality tags (`userId`, `orgRefId`, `memoryKey`, `query`, `memoryId`); zero raw query/content/secret logs.

### Recommended Additions (Not Modified in Phase 3.9)
1. Add `orynx.memory.qdrant.errors.total{operation, category}` (distinguishes `auth_error`, `timeout`, `unavailable`, `dimension_mismatch`).
2. Expose periodic Prometheus gauges for outbox queue depth (`pending`, `processing`, `failed`, `exhausted`) so alerting does not depend solely on polling `GET /api/v1/memory/semantic/status`.
3. Recommended alert thresholds (for future Prometheus activation):
   - Outbox `failed` / retry-exhausted rows `> 0` for `10m` → Warning.
   - `last_success_timestamp_seconds` lag `> 15m` while `pending > 0` → Critical.
   - Embedding error rate (`401`/`403`) `> 0` → Critical (credential/entitlement issue).
   - AI Kernel `outcome=degraded` ratio `> 20%` over `5m` → Warning.
   - `stale_finalizations_rejected` spike `> 3` in `5m` → Warning (lease duration too short).

---

## I. Outstanding Blockers

| # | Item | Classification | Owner / Next Step |
|---:|---|---|---|
| 1 | NVIDIA embedding model entitlement (`ORYNX_EMBED_API_KEY`) | `BLOCKED — requires user action` | User verifies embedding access & entitlement in NVIDIA Build account. |
| 2 | Final NVIDIA model ID & exact vector dimensions confirmation | `UNVERIFIED — insufficient evidence` | Confirm `nvidia/llama-nemotron-embed-1b-v2` (`2048` dims) or approved alternative. |
| 3 | Live `QDRANT_API_KEY` provisioning | `BLOCKED — requires user action` | User generates and stores secure key outside Git. |
| 4 | `docker-compose.yml:502` `/readyz` healthcheck missing `api-key` header | `BLOCKED — requires user action` | Approve separate minimal edit + verify in Gate B. |
| 5 | Live `V28`, `V2`, `V3` Flyway migrations & PostgreSQL backup | `DEFERRED — intentionally postponed` | Execute in Gate C/D after explicit authorization. |
| 6 | Live Qdrant profile startup & service redeployment | `DEFERRED — intentionally postponed` | Execute in Gate D after Gates A–C pass. |
| 7 | NVIDIA rate-limit numbers | `UNVERIFIED — insufficient evidence` | Observe headers during Gate A single-probe test. |
| 8 | Qdrant error counter & outbox depth gauges | `DEFERRED — intentionally postponed` | Optional observability hardening post-activation. |
| 9 | Isolated PG17 + Qdrant v1.13.6 + Redis 7 E2E verification | `READY — verified` | Phases 3.6.1, 3.7, 3.8, 3.8.1 passed. |
| 10 | Safe-by-default flags & fail-closed security | `READY — verified` | Confirmed verbatim in source & tests. |

---

## J. Final Readiness Verdict

**`PHASE 3.9 PARTIAL — DOCUMENTED BLOCKERS REMAIN`**

All engineering, isolation, crash-recovery, and isolated infrastructure tests (PostgreSQL 17, Redis 7, Qdrant v1.13.6, and combined Spring Boot E2E) are verified. Live activation remains intentionally blocked on:
1. User-verified NVIDIA embedding model ID, exact dimensions, and account entitlement.
2. Secure `QDRANT_API_KEY` provisioning.
3. Separate approval to fix `docker-compose.yml:502` `/readyz` healthcheck auth header and execute Gates A–D (`V28` → `V2` → `V3` + Qdrant + service rollout).
