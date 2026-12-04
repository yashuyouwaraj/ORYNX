# OrynX Memory Service — Slice 1 Architecture & Cutover Guide

## 1. Overview (Slice 1)
`services/memory-service` is the standalone durable organizational memory and internal execution-snapshot service (default port `8086`), implementing full contract parity with `orchestrator-service` Steps 66 and 72 without modifying `orchestrator-service` or `gateway-service`.

### Scope Included in Slice 1
- **Dedicated persistence:** PostgreSQL 17 + Flyway (`flyway_schema_history_memory`), owning table `memory_service_entries` (`V1__create_memory_service_entries.sql`) so it can coexist alongside `orchestrator-service`'s `organizational_memory_entries` prior to cutover.
- **Public REST API parity (RS256 JWKS + fail-closed Redis revocation):**
  - `PUT /api/v1/memory` (create `201` / update `200`, optimistic locking `expectedVersion` -> `409 Conflict`)
  - `GET /api/v1/memory` (paginated active list filtered by `scope`, `scopeKey`, `tag`, `sourceAgentKey`, `keyPrefix`, max page size `100`)
  - `GET /api/v1/memory/lookup` (`404` if missing or expired)
  - `GET /api/v1/memory/{id}` (`404` on cross-tenant or expired)
  - `DELETE /api/v1/memory/{id}` (`204 No Content`, `404` on cross-tenant)
- **Internal execution snapshot API (`X-Service-Auth`, constant-time fail-closed):**
  - `POST /api/v1/memory/internal/snapshots` — requires `userId` and `workflowId`, verifies `executionId` and active `agentKeys` ownership, and returns `ExecutionMemoryBundleResponse` (`memory` + `agentMemories`) with strict precedence `ORG < WORKFLOW < AGENT < EXECUTION` under the combined `64`-entry / `32 KB` budget.
- **Validation & security parity:** Enforces secret/JWT/PEM/Bearer/Basic/URL-credential rejection, forbidden sensitive key tokens, `16 KB` max value, depth `<= 6`, `<= 16` tags, TTL `1..31,536,000s`, and strict tenant `userId` isolation.

### Explicitly Deferred
- Redis short-term working memory (`STM`), Qdrant vector/semantic recall, Neo4j knowledge graph, Kafka memory events, Dockerfile/Compose/K8s/CI wiring, and gateway/orchestrator cutover.

---

## 2. Contract & Cutover Prerequisites (Before Migrating Traffic)
`gateway-service` route `orchestrator-memory` (`/api/v1/memory/**`) still targets `orchestrator-service:8082`. Complete these steps before cutover:

1. **Missing orchestrator ownership endpoints (`agentKey`, `executionId`, and background callers):**
   - `OrchestratorScopeOwnershipClient.ownsWorkflow` calls `GET /api/v1/workflows/{workflowId}`, which already exists in `orchestrator-service`.
   - `OrchestratorScopeOwnershipClient.ownsAgent` currently calls `GET /api/v1/agents/{agentKey}`, but `orchestrator-service` (`AgentController`) only exposes `GET /api/v1/agents/{agentId}` with a **numeric `Long` ID** (plus paginated `GET /api/v1/agents`). Passing a string `agentKey` returns `400 Bad Request` and fails closed. Adding a tenant-scoped agent-by-key lookup endpoint in `orchestrator-service` is a required cutover prerequisite.
   - For `EXECUTION` scope upserts or `sourceExecutionId` provenance (where `workflowId` is not supplied in `UpsertMemoryRequest`), `OrchestratorScopeOwnershipClient` calls `GET /api/v1/executions/{executionId}` and fails closed if absent. Adding a tenant-scoped execution-by-ID lookup endpoint in `orchestrator-service` is required before enabling live `EXECUTION` writes through `memory-service`.
   - For `POST /api/v1/memory/internal/snapshots`, background callers (schedules, webhook triggers, HITL resumes, retries) authenticate with `X-Service-Auth` and do not have a user Bearer JWT; `OrchestratorScopeOwnershipClient` currently fails closed without a Bearer token, omitting `EXECUTION` and `AGENT` scopes. Before cutover, add an internal `X-Service-Auth` ownership-verification endpoint on `orchestrator-service` (or formalize an explicit `X-Service-Auth` trust contract for internal snapshot callers).
2. **Data migration from `organizational_memory_entries`:**
   - Backfill active rows from `organizational_memory_entries` into `memory_service_entries` (preserving `user_id`, `scope`, `scope_key`, `memory_key`, `value_json`, `tags_json`, provenance, `expires_at`, `version`, `created_at`, `updated_at`) during a brief write-freeze or dual-write window, then verify row counts and checksums.
3. **Orchestrator execution dispatch integration:**
   - Wire `orchestrator-service` `WorkflowService` to call `POST {MEMORY_SERVICE_URL}/api/v1/memory/internal/snapshots` with `X-Service-Auth` instead of querying `OrganizationalMemoryRepository` directly.
4. **Packaging, deployment & gateway cutover:**
   - Add `services/memory-service/Dockerfile`, Compose service, K8s manifests (`30-services/memory-service.yaml`, HPA, NetworkPolicy), and CI job (`backend-memory`).
   - Switch `gateway-service` route `orchestrator-memory` (`/api/v1/memory/**`) to `${MEMORY_SERVICE_URL:http://localhost:8086}`, run E2E tests, and retire `orchestrator-service`'s `OrganizationalMemoryController` and table in a follow-up migration.
