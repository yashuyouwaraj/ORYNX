# ORYNX Phase 3.9.13 — Organization-Scoped Semantic Memory Feature Gating

**`SEMANTIC MEMORY ACTIVATION NOT PERFORMED`**

## 1. Executive summary

Phase 3.9.13 implemented and verified an immutable, fail-closed, organization-scoped semantic-memory authorization boundary in both `memory-service` and `orchestrator-service` (AI Kernel), closing the architectural gap identified in Phase 3.9.12.

- Default allowlists are **empty** in both services (no organization enabled).
- All global semantic-memory feature flags remain **disabled** (`enabled=false`, `indexer-enabled=false`, `provider=none`, `ai-kernel.semantic-memory.enabled=false`).
- Zero Docker containers were started; `.env` and live databases were untouched; no commits or pushes were made.
- Focused test suites pass: `memory-service` **53 passed / 7 skipped / 0 failed** (`60` run); `orchestrator-service` **25 passed / 0 skipped / 0 failed** (`25` run); `docker compose config --quiet` exit `0`.

---

## 2. Preflight state

| Item | Observed Value |
|---|---|
| Branch | `main` |
| HEAD | `8b764392488006724396941e5aa26d460cf1e489` |
| Initial working tree | Clean tracked; untracked `PHASE_3_9_12_CONTROLLED_SEMANTIC_MEMORY_CANARY.md` |
| Host RAM (free / total) | `2.95 GB` / `13.86 GB` |
| Disk free (`C:` / `D:` / `E:`) | `31.52 GB` / `56.96 GB` / `200.46 GB` |
| Docker Engine | `29.8.1` (`0` running containers) |
| Semantic flags | All `false` / `none` |

---

## 3. Existing authorization architecture

- **User identity:** JWT/JWKS + Redis revocation via `MemoryAuthFilter` (`memory-service`) and `UserContextFilter` (`orchestrator-service`); internal service endpoints require constant-time `X-Service-Auth`.
- **Organization identity & status:** Resolved authoritatively by `EnterpriseService.resolveOrgForCreate` / `verifyOrgAccess` inside `orchestrator-service`, exposed to `memory-service` via `/api/v1/internal/ownership/orgs/resolve` and `/authorize-batch` (`InternalOwnershipController` ← `OrchestratorScopeOwnershipClient`).
- **Previous gap:** Semantic-memory flags were global booleans only; no allowlist gated indexing, retrieval, reindex, replay, or AI Kernel semantic context to specific organizations.

---

## 4. Authorization-flow diagram

```mermaid
flowchart TD
    Caller["User / Internal Request"] --> Auth["JWT / X-Service-Auth Filter"]
    Auth --> AiK["AI Kernel: AiKernelSemanticMemoryAccessPolicy"]
    AiK -->|"1. Flag + User + EnterpriseService"| Ent["EnterpriseService (ACTIVE org + ACTIVE membership)"]
    Ent -->|"2. orgRefId ∈ allowed-org-ref-ids"| MemClient["MemoryServiceClient (/internal/search/semantic)"]
    Caller --> MemSvc["memory-service: SemanticMemoryService"]
    MemClient --> MemSvc
    MemSvc --> Policy["SemanticMemoryOrganizationAccessPolicy"]
    Policy -->|"1. Flag + Operation + User"| Verifier["OrchestratorScopeOwnershipClient -> EnterpriseService"]
    Verifier -->|"2. orgRefId ∈ allowed-org-ref-ids"| Op{"Operation"}
    Op -->|"SEARCH"| Qdrant["Qdrant Search (filtered by userId + orgRefId)"]
    Qdrant --> PGPost["PG Post-Verification (ownership, org, allowlist, expiry, model, missionId)"]
    Op -->|"INDEX_ENQUEUE_UPSERT / WORKER"| Outbox["PG Outbox (SKIP LOCKED + claim_generation)"]
    Op -->|"INDEX_DELETE"| Del["Qdrant deletePoint (always preserved)"]
```

---

## 5. New configuration properties

| Service | Property | Env Var | Default | Validation |
|---|---|---|---|---|
| `memory-service` | `orynx.memory.semantic.allowed-org-ref-ids` | `ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS` | `""` (empty list) | Canonical `^[1-9][0-9]{0,18}$`; rejects null, blank, wildcard, `0`, negative, leading zero, non-numeric; frozen after `@PostConstruct` |
| `orchestrator-service` | `orynx.ai.kernel.semantic-memory.allowed-org-ref-ids` | `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS` | `""` (empty set) | Strict comma-split (`split(",", -1)`); same canonical positive numeric rule; immutable `Set.copyOf(...)` |

- Allowlist contents are **never logged**, **never exposed via public APIs**, and **never mutable via client requests**.
- Both services must be configured with the same canonical organization IDs during any future canary. If they diverge, `memory-service` remains authoritative and denies unlisted organizations (AI Kernel treats `UnauthorizedException` as fail-closed `auth_denied`).

---

## 6. Organization policy design

- **`SemanticMemoryOrganizationAccessPolicy`** (`services/memory-service/src/main/java/com/orynx/memory/semantic/SemanticMemoryOrganizationAccessPolicy.java`):
  - Operations: `INDEX_ENQUEUE_UPSERT`, `INDEX_PROCESS_UPSERT`, `INDEX_SCHEDULED`, `INDEX_DELETE`, `SEARCH`, `REINDEX`, `REPLAY_DEAD_LETTER`, `STATUS`.
  - Denial reasons: `FEATURE_DISABLED`, `OPERATION_DISABLED`, `MISSING_USER`, `VERIFIER_UNAVAILABLE`, `ORG_MISSING_OR_AMBIGUOUS`, `ORG_UNAUTHORIZED_OR_INACTIVE`, `ORG_NOT_ALLOWLISTED`.
  - `requireAllowed(...)` verifies user and authoritative org membership first (so unauthorized/forged orgs always throw `UnauthorizedException` even when semantic memory is disabled), then enforces master flag, operation flag, and allowlist.
- **`AiKernelSemanticMemoryAccessPolicy`** (`services/orchestrator-service/src/main/java/com/orynx/orchestrator/ai/kernel/AiKernelSemanticMemoryAccessPolicy.java`):
  - Defense-in-depth gate inside `orchestrator-service`. Rejects missing, ambiguous, unauthorized, suspended, revoked, and unlisted organizations before calling `MemoryServiceClient`.

---

## 7. Indexing enforcement points

- **Enqueue (`SemanticMemoryService.enqueueIndexOperation`):** `UPSERT` is suppressed unless `properties.isEnabled()` AND `entry.getOrgRefId()` is in the allowlist. `DELETE` continues to be enqueued for previously indexed rows regardless of allowlist or disabled state.
- **Scheduler (`MemoryVectorOutboxScheduler.drainOutbox`):** Runtime guard checks `semanticMemoryService.isIndexerEnabled()` (`enabled && indexerEnabled`).
- **Worker (`SemanticMemoryService.processPendingOutboxBatch`):**
  - `DELETE` items always execute `vectorStore.deletePoint` and fenced completion.
  - `UPSERT` items re-evaluate `accessPolicy.evaluateWorkerUpsert(item.userId, entry.orgRefId, item.orgRefId, ownershipVerifier)` **at execution time** (verifying master flag, org match, allowlist membership, and live active org/membership). Denied items record `orynx.memory.semantic.auth_denials.total{operation="index"}` and transition fenced to `DEAD_LETTER (NON_RETRYABLE)` with zero embedder/Qdrant calls.
  - `SKIP LOCKED`, `claim_generation` fencing, and bounded retry semantics remain intact.
- **Reindex (`reindexCurrentUser`) & replay (`replayDeadLetterForCurrentUser`):** Both enforce `accessPolicy.requireAllowed(...)` before querying or updating any rows.

---

## 8. Retrieval enforcement points

- `SemanticMemoryService.searchForUser(...)` (covering both `/api/v1/memory/search/semantic` and `/api/v1/memory/internal/search/semantic`) calls `accessPolicy.requireAllowed(Operation.SEARCH, ...)` **before** calling `embeddingProvider.embedQuery(...)` or `vectorStore.search(...)`.
- Passes non-null `authorizedOrgRefId` into `VectorStore.VectorSearchFilter`.
- PostgreSQL post-verification checks `entry != null`, `Objects.equals(authorizedOrgRefId, entry.getOrgRefId())`, `accessPolicy.isOrgAllowlisted(entry.getOrgRefId())`, expiry, scope, embedding model, and authoritative `missionId`.
- `getStatusForCurrentUser` returns `semanticEnabled = properties.isEnabled() && accessPolicy.isOrgAllowlisted(authorizedOrgRefId)` scoped strictly to the caller's authorized org.

---

## 9. AI Kernel enforcement points

- `AiKernelService.retrieveSemanticMemoryIfEnabled(...)` evaluates `AiKernelSemanticMemoryAccessPolicy` before calling `memoryServiceClient.searchSemantic(...)`.
- `FEATURE_DISABLED` returns `null`.
- `MISSING_USER`, `ENTERPRISE_UNAVAILABLE`, `ORG_UNAUTHORIZED_OR_INACTIVE` record `outcome=auth_denied` and throw `UnauthorizedException` (fail closed).
- `ORG_MISSING`, `ORG_AMBIGUOUS`, `ORG_NOT_ALLOWLISTED` record `outcome=org_denied` and return `null` (zero call to `memory-service`, ordinary mission execution preserved).
- If `memory-service` rejects an allowlisted org (config mismatch), `UnauthorizedException` propagates fail closed.
- Prompt-injection filtering, secret redaction, `<untrusted_memory_data>` delimiters, `4000`-char context budget, provenance, and HITL requirements remain unchanged.

---

## 10. Allowlist removal behavior

- New semantic retrieval → denied.
- New `UPSERT` enqueue → suppressed (authoritative PG row preserved).
- Existing pending `UPSERT` in outbox → denied at worker execution boundary, moved fenced to `DEAD_LETTER (NON_RETRYABLE)` with zero embedder/Qdrant calls.
- Required `DELETE` events → still enqueued (for previously indexed rows) and processed to remove stale derived vectors.
- PostgreSQL memory records → intact.
- Qdrant points → not destructively purged on config reload.
- Dead-letter entries → never auto-replayed; replay requires current allowlist + org authorization.
- Re-adding an org → does not trigger an uncontrolled full reindex.

---

## 11. Security review

- **Authorization before Qdrant:** Enforced in both `searchForUser` and `processPendingOutboxBatch`.
- **Internal endpoint parity:** `/internal/search/semantic` routes through `searchForUser`; `/reindex` and replay enforce `requireAllowed`.
- **Allowlist leakage:** Never logged or returned in APIs; `MemoryMetrics.recordSemanticAuthDenial` adds only bounded tag value `"index"`.
- **Immutability:** `SemanticMemoryProperties.setAllowedOrgRefIds` throws after `@PostConstruct`; returned lists/sets are unmodifiable; `AiKernelSemanticMemoryAccessPolicy` stores `Set.copyOf(...)`.
- **No test bypass:** No permissive default or production bypass flag introduced.

---

## 12. Test results

| Suite | Run | Passed | Skipped | Failed | Notes |
|---|---:|---:|---:|---:|---|
| `memory-service` (14 classes) | `60` | `53` | `7` | `0` | Skipped: 6 `LocalEmbeddingProviderRealHttpIntegrationTest` + 1 `SemanticMemoryFullRealInfraE2ETest` (live-infra gated) |
| `orchestrator-service` (7 classes) | `25` | `25` | `0` | `0` | Includes new `AiKernelPhase3913OrgGatingTest` (`5` tests) |
| `docker compose config --quiet` | `1` | `1` | `0` | `0` | Exit `0` |
| Python `test_service.py` | — | — | — | — | Not run (zero Python files modified) |

New test classes added:
- `services/memory-service/src/test/java/com/orynx/memory/semantic/SemanticMemoryPhase3913OrgGatingTest.java` (`5` tests)
- `services/orchestrator-service/src/test/java/com/orynx/orchestrator/ai/kernel/AiKernelPhase3913OrgGatingTest.java` (`5` tests)

---

## 13. Deployment configuration changes

- `docker-compose.yml`: added `ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS: ${ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS:-}` (`memory-service`) and `ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS:-}` (`orchestrator-service`).
- `services/memory-service/src/main/resources/application.properties`: added `orynx.memory.semantic.allowed-org-ref-ids=${ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS:}`.
- `services/orchestrator-service/src/main/resources/application.properties`: added `orynx.ai.kernel.semantic-memory.allowed-org-ref-ids=${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS:}`.
- `.env`: **not modified**.

---

## 14. Remaining limitations

- No canary organization identifier has been designated yet.
- `promtool` and live Prometheus scrape/alert firing remain unexecuted (requires container authorization).
- Combined live-infra test with the new allowlist was not run (`0` containers started per Phase 3.9.13 rules).
- Five tracked `.pyc` files under `services/local-embedding-service/` remain untouched from earlier commits.

---

## 15. Git status and HEAD

- Branch: `main`
- HEAD: `8b764392488006724396941e5aa26d460cf1e489`
- Commits / pushes: **none**
- Tracked changes: only Phase 3.9.13 source, config, and test files listed in final response.
- Untracked: `PHASE_3_9_12_CONTROLLED_SEMANTIC_MEMORY_CANARY.md`, `PHASE_3_9_13_ORGANIZATION_SCOPED_SEMANTIC_MEMORY_GATING.md`.

---

## 16. Explicit activation status

`SEMANTIC MEMORY ACTIVATION NOT PERFORMED`

Final verdict: `PHASE 3.9.13 COMPLETE — ORGANIZATION-SCOPED GATING VERIFIED`
