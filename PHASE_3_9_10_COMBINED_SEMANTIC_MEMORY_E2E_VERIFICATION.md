# ORYNX Phase 3.9.10 — Isolated Combined Infrastructure E2E Verification

> **Status:** Authorized combined real-infrastructure E2E verification **PASSED (`8/8` steps, `0` failures)** across real PostgreSQL 17.12 (Flyway V1–V4), real Qdrant v1.13.6 (`api-key` auth), real hardened `local-embedding-service` (ONNX Runtime CPU, `intfloat/multilingual-e5-small`, 384-d), and real `MemoryServiceApplication`. All temporary test containers and networks were removed cleanly. Normal ORYNX semantic memory configuration remains disabled.

---

## A. Executive Summary

Phase 3.9.10 closed the final **HIGH-4** blocker from Phases 3.9.8 and 3.9.9 by executing the complete real semantic-memory lifecycle against isolated live infrastructure (zero mocks for PostgreSQL, Qdrant, embedding HTTP inference, outbox, upsert, or retrieval):

`MemoryService` → `PostgreSQL 17.12` (Flyway V1–V4) → transactional outbox (`FOR UPDATE SKIP LOCKED` + lease + `claim_generation`) → `LocalEmbeddingProvider` (HTTP/1.1, origin allowlist, `X-Service-Auth`) → `intfloat/multilingual-e5-small` (ONNX CPU, 384-d L2-normalized) → `QdrantVectorStore` (`v1.13.6`, `api-key`, `Cosine`) → `SemanticMemoryService.search` → authoritative PostgreSQL ownership & lifecycle post-verification.

One small real-world hardening fix was applied to `QdrantVectorStore.java` (+2 lines: `.version(HttpClient.Version.HTTP_1_1)` and `.followRedirects(HttpClient.Redirect.NEVER)`), matching Phase 3.9.7's `LocalEmbeddingProvider` fix and preventing redirect forwarding of `api-key`.

- **Final Verdict:** **`PHASE 3.9.10 COMPLETE — COMBINED REAL INFRASTRUCTURE E2E VERIFIED`**

---

## B. Preflight

| Dimension | Value |
|---|---|
| Git Branch / HEAD | `main` @ `5721f7d053c58ac5eb6b413f30f3563ef5d138f0` (clean; includes Phases 3.9.7–3.9.9) |
| Host Free / Total RAM | `2.76 GB` preflight, `3.19 GB` pre-start / `13.86 GB` total (**PASS ≥ 2.5 GB gate**) |
| Disk Free | `C:` `31.89 GB`, `D:` `56.96 GB`, `E:` `200.46 GB` |
| Docker Engine | `29.8.1`, **`0` running containers** |
| Cached Images Used | `postgres:17`, `qdrant/qdrant:v1.13.6`, `orynx-local-embedding-service:latest` (`520 MB`), `orynx-memory-service:latest` (`469 MB`) |
| Model Artifact (`:ro`) | `C:\Users\AMANY\.orynx-model-cache\multilingual-e5-small` (`model_qint8_avx512_vnni.onnx` `112.86 MB`, `tokenizer.json` `16.29 MB`) |
| Authorization Status | Explicitly authorized by user (`YES, AUTHORIZE PHASE 3.9.10 to approve`) |

---

## C. Test Topology

All containers ran on an isolated internal Docker network **`orynx-e2e-3910-net` (`--internal`)** with zero host ports, zero existing ORYNX volumes, and ephemeral synthetic credentials (never printed).

| Container | Image | Limits | Isolation |
|---|---|---|---|
| `orynx-e2e-3910-postgres` | `postgres:17` | `512 MiB` / `1.0 CPU` | Ephemeral DB `orynx_e2e_3910`, user `orynx_e2e` |
| `orynx-e2e-3910-qdrant` | `qdrant/qdrant:v1.13.6` | `512 MiB` / `0.5 CPU` | Ephemeral storage, temp `QDRANT__SERVICE__API_KEY`, telemetry disabled |
| `orynx-e2e-3910-embed` (`local-embedding-service`) | `orynx-local-embedding-service:latest` | `640 MiB` / `1.0 CPU` | `User=orynx`, `ReadonlyRootfs=true`, `CapDrop=["ALL"]`, `no-new-privileges:true`, `Privileged=false`, model `:ro`, temp `X-Service-Auth` |
| `orynx-e2e-3910-java` (`--rm`) | `orynx-memory-service:latest` | `384 MiB` / `1.0 CPU` | Real `MemoryServiceApplication` (`WebApplicationType.NONE`), classes/deps mounted `:ro` |

---

## D. PostgreSQL 17 and Flyway (V1–V4)

- **Database:** `PostgreSQL 17.12` (`orynx_e2e_3910`)
- **Flyway Sequence:** `V1` → `V2` → `V3` → **`V4`** all applied cleanly (`success=true`), Hibernate `spring.jpa.hibernate.ddl-auto=validate` passed.
- **V4 Schema Verified:**
  - Columns present: `failure_classification`, `dead_lettered_at`, `replayed_at`, `claim_generation`, `lease_expires_at`.
  - Check constraints: `chk_mem_vec_outbox_status` includes `DEAD_LETTER`; `chk_mem_vec_outbox_fail_class` enforces `RETRYABLE`, `NON_RETRYABLE`, `TERMINAL`.
  - Partial index: `idx_mem_vec_outbox_dead_letter` created.
- **Step Result:** `step1_pg17_flyway_v1_v4 => PASS (330.0 ms)`

---

## E. Qdrant v1.13.6

- Invalid API key and missing API key on `/collections/**` both rejected with **`HTTP 401`**.
- Observation: Qdrant v1.13.6 `/readyz` returns `HTTP 200` regardless of `api-key` (unauthenticated health probe endpoint); strict authentication is enforced on all data/collection endpoints.
- Valid key passed `healthCheck()` (`true`) and created isolated collection `orynx_memories_e2e_3910` (`size=384`, `distance=Cosine`) with 7 payload indexes.
- Dimension mismatch (`128`) and distance mismatch (`Dot`) failed closed without destructive recreate.
- **Step Result:** `step2_qdrant_auth_and_schema => PASS (887.6 ms)`

---

## F. Local Embedding Service

- Container reached `/health/ready` `HTTP 200` with cold model load time **`25.4 s`** (first cold start).
- Hardening verified via `docker inspect`: `User=orynx`, `ReadonlyRootfs=true`, `CapDrop=["ALL"]`, `SecurityOpt=["no-new-privileges:true"]`, `Privileged=false`, `Ports={"8087/tcp":null}`, model bind `:ro`.
- Real inference verified: `provider=local`, `model=intfloat/multilingual-e5-small`, `dim=384`, finite floats, `p_norm=1.000000`, `q_norm=1.000000`, passage ≠ query vectors.
- Untrusted external endpoint (`https://integrate.api.nvidia.com/v1`) rejected before `X-Service-Auth` could be sent.
- Logs: `EMBED_LOG_LINES=5`, `EMBED_LOG_CONTAINS_CANARY=False`, `EMBED_LOG_CONTAINS_TOKEN=False`, `EMBED_LOG_CONTAINS_QKEY=False`.
- `/metrics`: `requests_total=17`, `failures_total=2` (expected HTTP 413 tests), `auth_failures_total=0`, `queue_rejected_total=0`, `tokens_total=366`, `model_ready=1`.
- **Step Result:** `step3_local_embedding_and_cred_safety => PASS (422.0 ms)`

---

## G. Java Integration

- Real `MemoryServiceApplication` booted with real JPA/Hibernate, real Flyway, real `MemoryService`, real `SemanticMemoryService`, real `RoutingEmbeddingProvider`, real `LocalEmbeddingProvider`, real `QdrantVectorStore`, and real `MemoryMetrics`.
- Only `ScopeOwnershipVerifier` was substituted with a synthetic `@Primary` in-memory verifier inside the test harness to model Org A (`1001`), Org B (`2002`), suspended org (`3003`), ambiguous user (`303`), missing org (`404`), and dynamic membership revocation without starting `orchestrator-service`.
- Fixed `QdrantVectorStore.java` (+2 lines): added `.version(HttpClient.Version.HTTP_1_1)` and `.followRedirects(HttpClient.Redirect.NEVER)`.

---

## H. End-to-End Indexing

- Created synthetic Org A memory (`userId=101`, `orgRefId=1001`, canary `CANARY_3910_DO_NOT_LOG_PASSAGE`).
- Verified PG row `embedding_status='PENDING'` and atomic `memory_vector_outbox` `PENDING` row before drain.
- Drained via `processPendingOutboxBatch()`: PG updated to `embedding_status='INDEXED'`, `embedding_model='intfloat/multilingual-e5-small'`, outbox `COMPLETED`.
- Independent raw HTTP `GET /collections/orynx_memories_e2e_3910/points/<uuid>` returned `HTTP 200` and confirmed payload contained **zero canary text** and **zero `valueJson`**.
- **Step Result:** `step4_e2e_create_index_and_retrieve => PASS (1276.7 ms)` (`e2e_index_ms=388.66`, `e2e_search_ms=82.75`, `top_score=0.9392`)

---

## I. Retrieval

- Real query embedding via `local-embedding-service`, filtered Qdrant search (`userId`, `orgRefId`, `scope`, `must_not` expiry), and PostgreSQL post-verification (`findByIdAndUserId`, `orgRefId`, `expiresAt`, batch org auth).
- Returned exact expected memory ID with `orgRefId=1001` provenance.

---

## J. Organization and Tenant Isolation (10/10 Checks PASS)

1. Org A retrieves Org A memory only.
2. Org B retrieves Org B memory only.
3. Cross-org (`userId=101` → `orgRefId=2002`, `userId=202` → `orgRefId=1001`) rejected (`UnauthorizedException`).
4. Forged Qdrant point (`memoryId=999999`, matching `userId`/`orgRefId`, absent from PG) dropped by PG post-verification.
5. Suspended org (`org-susp` / `3003`) rejected.
6. Revoked membership (`userId=101` revoked from Org A while vector remains in Qdrant) rejected on explicit org and returns `0` hits on null org.
7. Missing org (`userId=404`) rejected on status and reindex.
8. Ambiguous org (`userId=303`) rejected on status and reindex.
9. Scoped status returns Org A's exact counts; cross-org status rejected.
10. Authorized reindex queues only Org A's active row.
- **Step Result:** `step5_org_and_tenant_isolation => PASS (669.9 ms)`

---

## K. Expiry and Deletion

- Synthetic record with `ttlSeconds=2` was retrieved before expiry and excluded after `2.3 s`.
- Deleting indexed Org A memory removed PG row and created `DELETE` outbox event atomically; draining removed vector from Qdrant (independent `GET /points/<uuid>` returned `HTTP 404`).
- Inserting a stale `UPSERT` outbox row for the deleted `memoryId` triggered orphan cleanup; vector remained `HTTP 404` (no resurrection).
- **Step Result:** `step6_expiry_and_deletion => PASS (2645.3 ms)`

---

## L. Retry, Dead-Letter, Replay and Stale-Worker Fencing

- **Retryable failure:** Bad Qdrant key → outbox `FAILED:RETRYABLE:1`; after recovery & due timestamp → `COMPLETED`.
- **Non-retryable failure:** `>512` tokens → real Python `HTTP 413` → direct `DEAD_LETTER:NON_RETRYABLE` (`attempts=1`, `dead_lettered_at` set).
- **Authorized replay:** Cross-org replay rejected; Org A replay reset `DEAD_LETTER` → `PENDING` (`attempts=0`, `replayed_at` set, `claim_generation` incremented).
- **Retry exhaustion:** Seeded `attempts=4/5` + retryable failure → `DEAD_LETTER:TERMINAL`.
- **Stale-worker fencing:** `worker-a` lease expired → `recoverExpiredLeases` → `worker-b` claimed higher `claim_generation` → `worker-a`'s `finalizeCompleted` and `finalizeDeadLetter` returned `0`, while `worker-b`'s `finalizeCompleted` returned `1`.
- **Delivery semantics:** **At-least-once** (idempotent Qdrant point IDs & PG post-verification).
- **Step Result:** `step7_retry_dead_letter_replay_and_fencing => PASS (454.0 ms)`

---

## M. Disabled-State Verification

- In an isolated `enabled=false` instance against PG 17: `UPSERT` and unindexed `DELETE` were suppressed; `DELETE` of a previously indexed entry was durably enqueued; `processPendingOutboxBatch()` returned `0` without purging pending rows; re-enabling drained the preserved `DELETE` cleanly.
- Normal ORYNX Compose configuration verified unchanged: `ORYNX_MEMORY_SEMANTIC_ENABLED="false"`, `ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED="false"`, `ORYNX_EMBED_PROVIDER=none`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED="false"`.
- **Step Result:** `step8_disabled_state_safety => PASS (88.5 ms)`

---

## N. Performance and Resources

| Metric | Value |
|---|---|
| `orynx-e2e-3910-postgres` RAM (pre / post / limit) | `66.45` / `73.96 MiB` / `512 MiB` (`14.45%`), CPU `0.02%` |
| `orynx-e2e-3910-qdrant` RAM (pre / post / limit) | `17.72` / `26.81 MiB` / `512 MiB` (`5.24%`), CPU `0.07%` |
| `orynx-e2e-3910-embed` RAM (pre / post / limit) | `442.2` / `446.8 MiB` / `640 MiB` (`69.81%`), CPU `0.15%` |
| Total 3-Service Docker RSS (post-test) | **`547.57 MiB`** |
| Embedder cold model load time | `25.4 s` |
| Passage / Query embedding latency (real HTTP) | `361.83 ms` (cold) / `39.68 ms` |
| End-to-end indexing latency (`outbox`→`ONNX`→`Qdrant`→`PG`) | `388.66 ms` |
| End-to-end retrieval latency (`ONNX`→`Qdrant`→`PG`) | `82.75 ms` |
| External / paid API calls | **`0`** (`\$0`) |

---

## O. Test Evidence

### Combined Real-Infrastructure E2E (`orynx-e2e-3910-net`)
- `SemanticMemoryFullRealInfraE2ETest`: **`8/8 PASS`, `0` failed** (`E2E_EXIT_CODE=0`).

### Focused Regression Suites (Host Maven, Zero Infrastructure)
- `memory-service`: **44 passed, 7 skipped, 0 failed**
  - `MemoryMetricsTest` (2), `MemorySecurityTest` (4), `LocalEmbeddingProviderTest` (7), `MemoryVectorOutboxCrashRecoveryTest` (5), `QdrantVectorStoreHttpTest` (7), `SemanticMemoryEndToEndLifecycleTest` (2), `SemanticMemoryPhase31HardeningTest` (5), `SemanticMemoryPhase34SecurityTest` (4), `SemanticMemoryPhase399RemediationTest` (5), `SemanticMemoryPhase3Test` (3)
  - Skipped on host (env-gated): `LocalEmbeddingProviderRealHttpIntegrationTest` (6), `SemanticMemoryFullRealInfraE2ETest` (1)
- `orchestrator-service`: **20 passed, 0 skipped, 0 failed**
  - `AiKernelSemanticMemoryIntegrationTest` (7), `SemanticMemoryContextHelperTest` (1), `InternalOwnershipOrgResolveControllerTest` (4), `MemoryOwnershipContractsTest` (3), `MemoryServiceClientTest` (3), `TaskMemoryWriteBackServiceTest` (2)

---

## P. Cleanup

- Removed temporary containers: `orynx-e2e-3910-postgres`, `orynx-e2e-3910-qdrant`, `orynx-e2e-3910-embed`.
- Removed temporary network: `orynx-e2e-3910-net`.
- Removed temp credential file (`$env:TEMP\orynx-3910.env`).
- Verified: **`RUNNING_COUNT=0`**, zero `orynx-e2e-3910` containers or networks remain, `orynx-local-embedding-service:latest` (`520MB`), model cache, and existing ORYNX volumes untouched.

---

## Q. Git Integrity

- **Branch / HEAD:** `main` @ `5721f7d053c58ac5eb6b413f30f3563ef5d138f0` (unchanged)
- **Modified:** `services/memory-service/src/main/java/com/orynx/memory/semantic/QdrantVectorStore.java` (+2 lines: `HTTP_1_1` + `Redirect.NEVER`)
- **Untracked:**
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryFullRealInfraE2ETest.java`
  - `PHASE_3_9_10_COMBINED_SEMANTIC_MEMORY_E2E_VERIFICATION.md`
- **Commits / pushes:** `NONE`

---

## R. Remaining Blockers

- **No CRITICAL or HIGH blockers remain for controlled activation.**
- **MEDIUM operational follow-ups** (non-blocking for controlled pilot, recommended before broad rollout):
  - Align default `ORYNX_LOCAL_EMBED_MODEL_DIR` in `docker-compose.yml` with host cache path.
  - Add Prometheus scrape targets for `local-embedding-service` / `qdrant`, outbox depth/age gauges, and semantic alert rules.
  - Add `embeddingModel` and `missionId` to Qdrant payload metadata.

---

## S. Final Verdict

**`PHASE 3.9.10 COMPLETE — COMBINED REAL INFRASTRUCTURE E2E VERIFIED`**
