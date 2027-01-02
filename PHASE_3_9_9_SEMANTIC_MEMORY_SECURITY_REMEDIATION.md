# ORYNX Phase 3.9.9 — Semantic Memory Security Remediation & Integration Hardening

> **Status:** All source-level security, authorization, Compose wiring, disabled-state outbox, and dead-letter remediations from Phase 3.9.8 are implemented and verified by **64/64 zero-infrastructure unit tests** plus static `docker compose config` validation. Combined real infrastructure E2E (`PostgreSQL 17` + `Qdrant v1.13.6` + `local-embedding-service` + `memory-service`) is **deferred pending explicit user authorization**. Semantic memory remains disabled.

---

## A. Executive Summary

Phase 3.9.9 resolved every source-level blocker identified in Phase 3.9.8 with minimal, surgical changes:

- **CRITICAL-1 (Fixed):** `LocalEmbeddingProvider` and `SemanticMemoryProperties` now enforce a strict canonical-origin allowlist (`ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS`, default `http://local-embedding-service:8087`) **before** constructing any request or attaching `X-Service-Auth`. Plain HTTP is restricted to explicitly approved local hosts (`local-embedding-service`, `127.0.0.1`, `localhost`, `::1`); remote hosts require explicit HTTPS allowlisting; user-info, queries, fragments, unexpected ports, malformed URLs, and redirects are rejected fail-closed.
- **HIGH-3 (Fixed):** `POST /api/v1/memory/reindex` now requires authoritative organization verification via `ScopeOwnershipVerifier.resolveAuthorizedOrgRefId` before enqueueing work, paginates cleanly over `PageRequest(0..99, 100)`, double-checks `userId` + `orgRefId` per row, and fails closed when unavailable, missing, ambiguous, suspended, or revoked.
- **HIGH-2 (Fixed):** `GET /api/v1/memory/semantic/status` now scopes all outbox counts (`PENDING`, `PROCESSING`, `FAILED`, `DEAD_LETTER`, `COMPLETED`) strictly by authenticated `userId` and authoritative `orgRefId`. Global operator counts moved to `GET /api/v1/memory/internal/semantic/status` (protected by `X-Service-Auth`).
- **HIGH-1 (Fixed):** `docker-compose.yml` now explicitly forwards `ORYNX_MEMORY_SERVICE_TIMEOUT_MS`, `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_{ENABLED,TOP_K,MAX_CONTEXT_CHARS,MIN_SCORE}`, and `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS` with disabled defaults (`false` / `none`).
- **Outbox Reliability (Fixed):**
  - Disabled-state safeguards suppress `UPSERT` and unindexed `DELETE` while preserving durable `DELETE` outbox entries for previously indexed records.
  - Additive Flyway migration `V4__add_memory_vector_outbox_dead_letter.sql` adds explicit `DEAD_LETTER` state, `failure_classification` (`RETRYABLE`, `NON_RETRYABLE`, `TERMINAL`), `dead_lettered_at`, and `replayed_at`. Non-retryable errors transition directly to `DEAD_LETTER` without burning retry budget; retry exhaustion transitions to `DEAD_LETTER` (`TERMINAL`); error diagnostics are secret-redacted; stale-worker fencing protects terminal transitions; authorized replay is org-scoped and increments `claim_generation`.
- **HIGH-4 (Deferred):** Combined real infrastructure E2E requires explicit authorization to start PostgreSQL 17 + Qdrant v1.13.6 + `local-embedding-service` (~1.9–2.1 GB RAM against ~3.09 GB free).

- **Final Verdict:** **`PHASE 3.9.9 PARTIAL — SOURCE REMEDIATION COMPLETE WITH E2E DEFERRED`**

---

## B. Preflight & Git Integrity

| Dimension | Value |
|---|---|
| Git Branch / HEAD | `main` @ `ba6269e2383611fb0948eede8a607c1babc265f3` |
| Host RAM (Free / Total) | `3.09 GB` / `13.86 GB` |
| Disk Free | `C:` `31.91 GB`, `D:` `56.96 GB`, `E:` `200.46 GB` |
| Docker Engine | `29.8.1`, **`0` running containers** |
| Pre-Existing Changes Preserved | Phase 3.9.7 `LocalEmbeddingProvider.java`, `LocalEmbeddingProviderTest.java`, `LocalEmbeddingProviderRealHttpIntegrationTest.java`, `PHASE_3_9_7_*.md`, `PHASE_3_9_8_*.md` |
| `.env` / Live DB / Memory Data | Unmodified |

---

## C. Critical Credential-Leak Remediation (`CRITICAL-1`)

- **Files:** `LocalEmbeddingProvider.java`, `SemanticMemoryProperties.java`, `application.properties`, `docker-compose.yml`
- **Trust Policy (`validateTrustedEndpoint`):**
  - Rejects blank/malformed URIs, user-info (`user:pass@`), query strings, fragments, non-`http`/`https` schemes, invalid ports.
  - Plain `http` allowed **only** for `local-embedding-service`, `127.0.0.1`, `localhost`, `::1` **and** exact canonical origin match in `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS`.
  - Remote plain `http` is rejected even if mistakenly listed in `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS`.
  - Remote `https` allowed **only** when its exact canonical origin `https://host:port` is explicitly listed.
  - Executed both in `SemanticMemoryProperties.validateConfiguration()` (`@PostConstruct`) and inside `embedBatchWithInputType` **before** building `HttpRequest` or attaching `X-Service-Auth`.
  - `HttpClient.Redirect.NEVER` remains enforced; redirect targets receive `0` requests.
- **Evidence:** `LocalEmbeddingProviderTest.enforcesStrictEndpointAllowlistAndNeverLeaksServiceAuthOrFollowsRedirects` (`PASS`).

---

## D. Reindex Authorization (`HIGH-3`)

- **Files:** `MemoryController.java`, `SemanticMemoryService.java`, `MemoryEntryRepository.java`
- `POST /api/v1/memory/reindex?orgKey=...&orgRefId=...` calls `requireAuthorizedOrgRefId(userId, orgKey, assertedOrgRefId, bearerToken)` via `ScopeOwnershipVerifier` before enqueueing any outbox work.
- Fails closed on missing/null org, ambiguous org, unauthorized/cross-org, suspended org, revoked membership, or unavailable verifier.
- Uses `findActiveByUserIdAndOrgRefId` (paginated `100` rows/page, bounded to `100` pages) and double-checks `userId` + `orgRefId` per entry.
- **Evidence:** `SemanticMemoryPhase399RemediationTest.reindexEnforcesAuthoritativeOrgAuthAndPaginatesOver100Rows` (`PASS`).

---

## E. Status API Scoping (`HIGH-2`)

- **Files:** `MemoryController.java`, `SemanticMemoryService.java`, `SemanticMemoryDtos.java`, `MemoryVectorOutboxRepository.java`
- User-facing `GET /api/v1/memory/semantic/status?orgKey=...&orgRefId=...` calls `getStatusForCurrentUser` and queries `countByUserIdAndOrgRefIdAndStatus` for all 5 states (`PENDING`, `PROCESSING`, `FAILED`, `DEAD_LETTER`, `COMPLETED`), returning `scopedOrgRefId`.
- Global counts moved strictly to internal `GET /api/v1/memory/internal/semantic/status` (`X-Service-Auth`).
- **Evidence:** `SemanticMemoryPhase399RemediationTest.statusEndpointStrictlyScopesCountsByUserAndAuthorizedOrg` (`PASS`).

---

## F. Compose Configuration Wiring (`HIGH-1`)

| Java property | Environment variable | Compose mapping | Default |
|---|---|---|---|
| `orynx.memory.service.enabled` | `ORYNX_MEMORY_SERVICE_ENABLED` | `orchestrator-service` | `false` |
| `orynx.memory.service.fail-open` | `ORYNX_MEMORY_SERVICE_FAIL_OPEN` | `orchestrator-service` | `false` |
| `orynx.memory.service.timeout-ms` | `ORYNX_MEMORY_SERVICE_TIMEOUT_MS` | `orchestrator-service` | `2000` |
| `orynx.ai.kernel.semantic-memory.enabled` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED` | `orchestrator-service` | `false` |
| `orynx.ai.kernel.semantic-memory.top-k` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_TOP_K` | `orchestrator-service` | `5` |
| `orynx.ai.kernel.semantic-memory.max-context-chars` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MAX_CONTEXT_CHARS` | `orchestrator-service` | `4000` |
| `orynx.ai.kernel.semantic-memory.min-score` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MIN_SCORE` | `orchestrator-service` | `0.25` |
| `orynx.memory.semantic.embedding-local-allowed-origins` | `ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS` | `memory-service` | `http://local-embedding-service:8087` |
| `orynx.memory.semantic.enabled` | `ORYNX_MEMORY_SEMANTIC_ENABLED` | `memory-service` | `false` |
| `orynx.memory.semantic.embedding-provider` | `ORYNX_EMBED_PROVIDER` | `memory-service` | `none` |

Static validation: `docker compose config --quiet` exited `0`; all rendered defaults verified disabled (`false` / `none`).

---

## G. Outbox Disabled-State Behavior

- `enqueueIndexOperation`:
  - When `properties.isEnabled() == false`: suppresses `UPSERT` (authoritative PG row retained; reindex upon activation avoids backlog growth); suppresses `DELETE` for unindexed rows; **durably enqueues `DELETE` for previously indexed entries** (`embeddingStatus == "INDEXED"` or `indexedAt != null`) so Qdrant cleanup is never lost.
- `processPendingOutboxBatch`: returns `0` immediately when `!properties.isEnabled() || !vectorStore.isConfigured()` without claiming or deleting pending rows.
- **Evidence:** `SemanticMemoryPhase399RemediationTest.disabledStateSuppressesUpsertAndUnindexedDeleteButPreservesIndexedDelete` (`PASS`).

---

## H. Dead-Letter & Retry Behavior

- **Additive Migration (NOT executed against live DB):** `services/memory-service/src/main/resources/db/migration/V4__add_memory_vector_outbox_dead_letter.sql`
  - Extends `chk_mem_vec_outbox_status` with `'DEAD_LETTER'`.
  - Adds `failure_classification` (`RETRYABLE`, `NON_RETRYABLE`, `TERMINAL`), `dead_lettered_at`, `replayed_at`, and partial index `idx_mem_vec_outbox_dead_letter`.
- **Transitions:**
  - Transient (`retryable=true`, `nextAttempts < maxAttempts`) → `FAILED` (`RETRYABLE`) with exponential backoff (`5s..300s`).
  - Non-retryable (`retryable=false`) → directly `DEAD_LETTER` (`NON_RETRYABLE`), without burning retry budget.
  - Exhausted (`retryable=true`, `nextAttempts >= maxAttempts`) → `DEAD_LETTER` (`TERMINAL`).
- **Safety:** `claimDueBatch` excludes `DEAD_LETTER`; `finalizeDeadLetter` fences on `claim_generation` + unexpired lease; `sanitizeError` redacts Bearer/JWT/secret tokens; `replayDeadLetterForCurrentUser` requires authoritative org auth and increments `claim_generation`.
- **Delivery Semantics:** **At-least-once** (NOT exactly-once).

---

## I. Combined Real Infrastructure E2E (`HIGH-4`)

| Layer | Status |
|---|---|
| Source verified | CRITICAL-1, HIGH-1, HIGH-2, HIGH-3, V4 schema, disabled-state outbox |
| Unit tested | **64/64 PASS** (zero-infra Maven tests across `memory-service` + `orchestrator-service`) |
| Mock integration tested | `SemanticMemoryEndToEndLifecycleTest` (`2/2`), `QdrantVectorStoreHttpTest` (`7/7`), `AiKernelSemanticMemoryIntegrationTest` (`7/7`) |
| Real HTTP tested | Phase 3.9.7 `LocalEmbeddingProviderRealHttpIntegrationTest` (`6/6 PASS` against live Docker `local-embedding-service`) |
| Real infrastructure E2E tested | **DEFERRED** (requires explicit authorization to start containers) |

**Proposed Authorized Test Resources (NOT started):**
- `postgres:17` (`512 MiB`) + `qdrant/qdrant:v1.13.6` (`512 MiB`) + `orynx-local-embedding-service:latest` (`~431–640 MiB`) + temporary Java test runner (`384 MiB`).
- Total peak envelope: **~1.9–2.1 GB RAM** (host currently has `3.09 GB` free). Isolated temp storage only; existing ORYNX volumes untouched.

---

## J. Security Findings

- **Resolved:** CRITICAL-1 (`X-Service-Auth` external URL leak), HIGH-1 (Compose AI Kernel env wiring), HIGH-2 (global `/semantic/status`), HIGH-3 (unscoped `/reindex`), disabled-state outbox backlog, missing `DEAD_LETTER` state, non-retryable retry burn, secret redaction in `last_error`.
- **Remaining:**
  - `HIGH-4`: Combined real PG 17 + Qdrant v1.13.6 + `local-embedding-service` E2E deferred pending authorization.
  - `MEDIUM`: `ORYNX_LOCAL_EMBED_MODEL_DIR` default mismatch in Compose; `MemoryEntry.embedding_status` not updated on failure or reset on update; `missionId`/`embeddingModel` missing from Qdrant payload; Prometheus scrape/alerts missing for `local-embedding-service`, `qdrant`, and outbox depth.

---

## K. Test Evidence

| Service | Test Class | Run | Passed | Failed | Skipped |
|---|---|---:|---:|---:|---:|
| `memory-service` | `LocalEmbeddingProviderTest` | 7 | 7 | 0 | 0 |
| `memory-service` | `SemanticMemoryPhase399RemediationTest` | 5 | 5 | 0 | 0 |
| `memory-service` | `QdrantVectorStoreHttpTest` | 7 | 7 | 0 | 0 |
| `memory-service` | `SemanticMemoryPhase3Test` | 3 | 3 | 0 | 0 |
| `memory-service` | `SemanticMemoryPhase31HardeningTest` | 5 | 5 | 0 | 0 |
| `memory-service` | `SemanticMemoryPhase34SecurityTest` | 4 | 4 | 0 | 0 |
| `memory-service` | `MemoryVectorOutboxCrashRecoveryTest` | 5 | 5 | 0 | 0 |
| `memory-service` | `SemanticMemoryEndToEndLifecycleTest` | 2 | 2 | 0 | 0 |
| `memory-service` | `MemorySecurityTest` | 4 | 4 | 0 | 0 |
| `memory-service` | `MemoryMetricsTest` | 2 | 2 | 0 | 0 |
| `memory-service` | `LocalEmbeddingProviderRealHttpIntegrationTest` | 6 | 0 | 0 | 6 |
| `orchestrator-service` | `AiKernelSemanticMemoryIntegrationTest` | 7 | 7 | 0 | 0 |
| `orchestrator-service` | `SemanticMemoryContextHelperTest` | 1 | 1 | 0 | 0 |
| `orchestrator-service` | `InternalOwnershipOrgResolveControllerTest` | 4 | 4 | 0 | 0 |
| `orchestrator-service` | `MemoryOwnershipContractsTest` | 3 | 3 | 0 | 0 |
| `orchestrator-service` | `TaskMemoryWriteBackServiceTest` | 2 | 2 | 0 | 0 |
| **Total** | **16 classes** | **70** | **64** | **0** | **6** |

Static validation: `docker compose config --quiet` → exit `0`.

---

## L. Remaining Activation Blockers

1. **HIGH-4:** Execute authorized combined real infrastructure E2E (`PostgreSQL 17` + `Qdrant v1.13.6` + `local-embedding-service` + `memory-service`, including Flyway V4 migration).
2. **MEDIUM:** Operational follow-ups (model dir default, Prometheus scrape/alerts, Qdrant `embeddingModel`/`missionId` payload fields).

---

## M. Git Integrity

- **Branch / HEAD:** `main` @ `ba6269e2383611fb0948eede8a607c1babc265f3` (unchanged)
- **Modified:**
  - `docker-compose.yml`
  - `services/memory-service/src/main/java/com/orynx/memory/controller/MemoryController.java`
  - `services/memory-service/src/main/java/com/orynx/memory/metrics/MemoryMetrics.java`
  - `services/memory-service/src/main/java/com/orynx/memory/repository/MemoryEntryRepository.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/LocalEmbeddingProvider.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/MemoryVectorOutboxEntry.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/MemoryVectorOutboxRepository.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryDtos.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryProperties.java`
  - `services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryService.java`
  - `services/memory-service/src/main/resources/application.properties`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderTest.java`
- **Untracked:**
  - `PHASE_3_9_7_JAVA_PYTHON_INTEGRATION_VERIFICATION.md`
  - `PHASE_3_9_8_SEMANTIC_MEMORY_ACTIVATION_READINESS_AUDIT.md`
  - `PHASE_3_9_9_SEMANTIC_MEMORY_SECURITY_REMEDIATION.md`
  - `services/memory-service/src/main/resources/db/migration/V4__add_memory_vector_outbox_dead_letter.sql`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/LocalEmbeddingProviderRealHttpIntegrationTest.java`
  - `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase399RemediationTest.java`
- **Commits / pushes:** `NONE`

---

## N. Final Verdict

**`PHASE 3.9.9 PARTIAL — SOURCE REMEDIATION COMPLETE WITH E2E DEFERRED`**
