# OrynX Realtime Service — Architecture & Safe Cutover Guide

## 1. Overview
`services/realtime-service` is the standalone Kafka-to-WebSocket/STOMP fan-out service (default port `8085`) designed to decouple live client streaming from `orchestrator-service` and unblock horizontal scaling (HPA) of `orchestrator-service` (see `docs/STEP73_KUBERNETES_DEPLOYMENT.md`).

### Implemented Flow (First End-to-End Slice)
1. **Kafka consumption (`RealtimeKafkaConsumer`, group `realtime-service`)**:
   - `workflow-events` → `/topic/workflows/{workflowId}` and `/user/{userId}/queue/workflows` (when `userId` is present)
   - `task-execution-events` → `/topic/workflows/{workflowId}/tasks` and `/user/{userId}/queue/tasks` (when `userId` is present)
   - `agent-messages` → `/topic/workflows/{workflowId}/agent-messages` and `/user/{userId}/queue/agent-messages` (sanitized `AgentMessagePayload`, omitting internal `userId`)
2. **Multi-replica Redis Pub/Sub fan-out (`RealtimeFanoutService` + `RedisFanoutConfig`)**:
   - Publishes `RealtimeDispatchEnvelope` JSON to Redis channel `orynx:realtime:fanout` (`orynx.realtime.redis-fanout.enabled=true`) so every `realtime-service` replica forwards events to its locally connected STOMP sessions.
   - Falls back to local STOMP delivery if Redis Pub/Sub is temporarily unavailable.
3. **Authentication & Tenant Authorization Parity**:
   - `CONNECT`: Validates RS256 JWKS JWT (with SSRF host allowlist, `iss`/`aud`/`exp`/`userId`, optional legacy HS256 flag, and fail-closed Redis revocation).
   - `SUBSCRIBE`: Re-validates expiry and revocation; allows `/user/queue/{workflows,tasks,agent-messages}`; delegates `/topic/workflows/{workflowId}[/tasks|/agent-messages]` ownership checks to `orchestrator-service` (`GET /api/v1/workflows/{workflowId}` with caller's Bearer JWT, fail-closed); rejects global topics (`/topic/workflows`, `/topic/tasks`, `/topic/agent-messages`).
   - `SEND`: Unconditionally rejected (`MessageDeliveryException`).
   - Outbound `MESSAGE`: Re-checks expiry and Redis revocation per recipient session, suppressing frames and closing invalid transport sessions (`CloseStatus.POLICY_VIOLATION`).

---

## 2. Cutover Status & Slice Progression

### Completed on `main`
1. **Slice 3A — `realtime-service` Foundation:**
   - Standalone WebSocket/STOMP relay on port `8085`, JWT/session authentication & tenant authorization parity, Kafka consumer (`realtime-service`), and Redis Pub/Sub fan-out (`orynx:realtime:fanout`).
2. **Slice 3B-1 — Kafka Event Wiring & Contract Parity:**
   - Post-commit Kafka event publishing from `orchestrator-service` for workflow/task lifecycle transitions, `userId` routing/privacy parity, executor rejection/shutdown handling, and W3C trace-context propagation.
3. **Slice 3B-2 — Packaging & Runtime Readiness:**
   - Added `services/realtime-service/Dockerfile`, restricted `:9100` metrics endpoint, `logback-spring.xml`, gateway `REALTIME_WS_SERVICE_URL` parameterization, Compose/Kubernetes/NetworkPolicy/Prometheus wiring, and CI container-build coverage.

### Slice 3C-1 — Reversible `/ws/**` Traffic Cutover (Current)
- **Docker Compose (`docker-compose.yml`):** `gateway-service` defaults `REALTIME_WS_SERVICE_URL` to `${REALTIME_WS_SERVICE_URL:-http://realtime-service:8085}` and depends on `realtime-service` (`condition: service_healthy`).
- **Kubernetes (`infra/kubernetes/10-configmaps.yaml`):** `gateway-service-config` sets `REALTIME_WS_SERVICE_URL` to `http://realtime-service.orynx.svc.cluster.local:8085` (with `gateway-service-netpol` -> `realtime-service:8085` already permitted in `infra/kubernetes/60-network-policies.yaml`).
- **Local Development (`services/gateway-service/src/main/resources/application.properties`):** Keeps `${REALTIME_WS_SERVICE_URL:${ORCHESTRATOR_SERVICE_URL:http://localhost:8082}}` so single-service local development continues working without running `realtime-service`.
- **Observability Inventory (`ObservabilityService`):** Updated static service inventory to 7 services including `realtime-service`.
- **Rollback Target Preserved:** `orchestrator-service` retains `WebSocketConfig` and STOMP push paths (`WorkflowEventPublisher`) intact during Slice 3C-1 so rollback requires configuration changes only.

---

## 3. Config-Only Rollback Procedure
No code deployment or schema rollback is needed to revert `/ws/**` traffic back to `orchestrator-service`:

- **Docker Compose:**
  Set `REALTIME_WS_SERVICE_URL=http://orchestrator-service:8082` in the environment (or revert `docker-compose.yml`) and recreate/restart `gateway-service`:
  ```bash
  REALTIME_WS_SERVICE_URL=http://orchestrator-service:8082 docker compose up -d --no-deps gateway-service
  ```
- **Kubernetes (`orynx` namespace):**
  Update `gateway-service-config` `REALTIME_WS_SERVICE_URL` to `http://orchestrator-service.orynx.svc.cluster.local:8082` and roll `gateway-service`:
  ```bash
  kubectl -n orynx patch configmap gateway-service-config --type merge \
    -p '{"data":{"REALTIME_WS_SERVICE_URL":"http://orchestrator-service.orynx.svc.cluster.local:8082"}}'
  kubectl -n orynx rollout restart deployment/gateway-service
  ```

---

## 4. Slice 3C-2 — Post-Soak Cleanup & Retirement (Deferred)
Do **not** retire orchestrator STOMP or enable orchestrator HPA until all post-cutover verification gates pass:
1. **Live Verification & Soak Gates:**
   - Build and boot the containerized stack (`realtime-service`, `gateway-service`, `orchestrator-service`, Kafka, Redis).
   - Run live end-to-end verification (`scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs`) and frontend WebSocket reconnect/fan-out checks.
   - Confirm stable production/staging soak with zero missed events or auth regressions.
2. **Cleanup Scope:**
   - Remove `WebSocketConfig` and STOMP push from `orchestrator-service`.
   - Add HPA resources in `infra/kubernetes/50-hpa.yaml` for `orchestrator-service` (and `realtime-service` if needed).
