# OrynX Memory Service — Architecture, Completion & Cutover Guide

## 1. Overview (Implemented Code State)
`services/memory-service` is the standalone durable organizational memory and internal execution-snapshot service (default port `8086`), implementing contract parity with `orchestrator-service` Steps 66 and 72 while keeping `orchestrator-service`'s legacy memory implementation and `organizational_memory_entries` table intact for rollback.

### Implemented on `main` + `feat/memory-completion`
- **Dedicated persistence:** PostgreSQL 17 + Flyway (`flyway_schema_history_memory`), owning `memory_service_entries` (`V1__create_memory_service_entries.sql`).
- **Public REST API parity (RS256 JWKS + fail-closed Redis revocation):**
  - `PUT /api/v1/memory` (create `201` / update `200`, optimistic locking `expectedVersion` and concurrent JPA lock conflicts -> `409 Conflict`)
  - `GET /api/v1/memory`, `GET /api/v1/memory/lookup`, `GET /api/v1/memory/{id}`, `DELETE /api/v1/memory/{id}`
- **Internal execution snapshot API (`X-Service-Auth`, constant-time fail-closed):**
  - `POST /api/v1/memory/internal/snapshots` — requires `userId` and `workflowId`, verifies `executionId` and active `agentKeys` ownership, and returns `ExecutionMemoryBundleResponse` (`memory` + `agentMemories`) with precedence `ORG < WORKFLOW < AGENT < EXECUTION` under the `64`-entry / `32 KB` budget.
- **Orchestrator ownership contracts & snapshot client (`orchestrator-service`):**
  - `GET /api/v1/agents/by-key/{agentKey}`, `GET /api/v1/executions/{executionId}`, and `GET /api/v1/internal/ownership/{workflows,executions,agents}/...` (`X-Service-Auth` + `X-User-Id` in `UserContextFilter`).
  - `MemoryServiceClient` wired into `WorkflowService.dispatchExecutionRequest` behind `orynx.memory.service.enabled=${ORYNX_MEMORY_SERVICE_ENABLED:false}` (fail-closed by default via `orynx.memory.service.fail-open=false`; forwards user Bearer token when present and uses `X-Service-Auth` for background executions).
- **Repeatable backfill migration tooling (`scripts/migration/`):**
  - `backfill-memory-service.sql`, `backfill-memory-service.sh`, and `backfill-memory-service.ps1` (default `--dry-run` / `-DryRun`; explicit `--apply` / `-Apply` performs batched cursor-based `INSERT ... ON CONFLICT DO NOTHING`, sequence sync via `setval`, and reconciliation checks without modifying or deleting `organizational_memory_entries`).
- **Deployment & CI readiness:**
  - `services/memory-service/Dockerfile`, `docker-compose.yml` (`memory-service` + `ORYNX_MEMORY_SERVICE_ENABLED=false` flag on orchestrator), Kubernetes manifests (`infra/kubernetes/30-services/memory-service.yaml`, `10-configmaps.yaml`, `15-secrets.template.yaml`, `50-hpa.yaml`, `60-network-policies.yaml`), and `.github/workflows/ci.yml` (`backend-memory` + `container-builds`).
- **Gateway routing & edge protection (`gateway-service`):**
  - Routes `/api/v1/memory/**` to `${MEMORY_SERVICE_URL:http://localhost:8086}` (`routes[21]`).
  - `JwtAuthenticationFilter` blocks `/api/v1/internal/**` and `/api/v1/memory/internal/**` (raw and decoded paths) with `404 Not Found` at the gateway edge.
- **Live Redis revocation integration test:**
  - `MemoryRedisRevocationIntegrationTest` verifies JTI revocation, `user:{id}:valid_after` cutoff, and fail-closed `INFRA_UNAVAILABLE` against live `redis:7-alpine` Testcontainers.

### Required Environment Variables
- **Shared / Auth / DB:** `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_DATA_REDIS_HOST`, `SPRING_DATA_REDIS_PORT`, `ORYNX_JWT_JWKS_URI`, `ORYNX_JWT_JWKS_ALLOWED_HOSTS`, `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`
- **Orchestrator cutover flags:** `MEMORY_SERVICE_URL` (default `http://localhost:8086`), `ORYNX_MEMORY_SERVICE_ENABLED` (default `false`), `ORYNX_MEMORY_SERVICE_FAIL_OPEN` (default `false`), `ORYNX_MEMORY_SERVICE_TIMEOUT_MS` (default `2000`)
- **Memory-service ownership delegation:** `ORCHESTRATOR_SERVICE_URL` (default `http://localhost:8082`), `ORYNX_MEMORY_OWNERSHIP_TIMEOUT_MS` (default `2000`)

---

## 2. Remaining Pre-Cutover & Operational Steps (Not Yet Executed)
Code integration is complete, but the following operational steps **must** be executed and approved before enabling live cutover in staging/production:

1. **Comprehensive cross-service E2E & regression testing:**
   - Run full repository test suites, Docker Compose multi-container smoke/E2E (`scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs`), and Kubernetes manifest validation against a cluster/validator.
2. **Database backfill execution & verification:**
   - Run `scripts/migration/backfill-memory-service.ps1` (or `.sh`) in dry-run mode first, then `--apply` / `-Apply` during a controlled write-freeze or maintenance window, confirming `missing_valid_rows = 0`.
3. **Controlled cutover & rollback:**
   - Enable `ORYNX_MEMORY_SERVICE_ENABLED=true` on `orchestrator-service` and deploy updated `gateway-service` (`MEMORY_SERVICE_URL=http://memory-service:8086`).
   - To roll back without data loss, set `ORYNX_MEMORY_SERVICE_ENABLED=false` and point `MEMORY_SERVICE_URL` back to `http://orchestrator-service:8082` while legacy `organizational_memory_entries` remains intact.
4. **Future deferred work:**
   - Redis short-term working memory (`STM`), Qdrant vector/semantic recall, Neo4j knowledge graph, and retiring `orchestrator-service`'s legacy memory controller/table after cutover soak.
