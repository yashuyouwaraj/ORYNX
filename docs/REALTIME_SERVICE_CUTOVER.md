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

## 2. Requirements for Safe Cutover from `orchestrator-service`
`orchestrator-service` still serves `/ws` today; **no cutover has been performed yet**. Complete these prerequisites before switching traffic:

1. **Event-producer coverage parity:**
   - Currently `orchestrator-service` pushes several lifecycle transitions directly via `WorkflowEventPublisher` without publishing to `workflow-events` (e.g., pause/resume/cancel/completion updates) and `TaskExecutionEvent` / `WorkflowRealtimeEvent` on Kafka do not yet carry `userId` for `/user/queue/*` delivery.
   - Ensure `orchestrator-service` publishes all workflow status transitions to `workflow-events` (with `userId` for `/user/queue/workflows` routing) and `task-execution-events` includes `userId` (or resolve workflow owner in `realtime-service`) before removing orchestrator STOMP push.
2. **Packaging & deployment wiring:**
   - Add `services/realtime-service/Dockerfile` (matching the pinned Temurin 21 + OTel agent + non-root `orynx` pattern).
   - Add `realtime-service` to `docker-compose.yml`, `infra/kubernetes/30-services/realtime-service.yaml`, `50-hpa.yaml`, `60-network-policies.yaml`, and `.github/workflows/ci.yml`.
3. **Gateway cutover (`gateway-service`):**
   - Point route `orchestrator-websocket` (`Path=/ws/**,/ws`) from `${ORCHESTRATOR_SERVICE_URL:http://localhost:8082}` to `${REALTIME_SERVICE_URL:http://localhost:8085}`.
   - Verify end-to-end with `scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs` and live frontend WebSocket reconnect/handoff tests.
4. **Post-cutover cleanup & orchestrator HPA:**
   - Remove `WebSocketConfig` and STOMP push from `orchestrator-service`, then add an `orchestrator-service` HPA in `infra/kubernetes/50-hpa.yaml`.
