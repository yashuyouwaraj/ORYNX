# OrynX Step 67 (Proposed) — Realtime Agent Handoff Streaming & Phase 2 Cross-Service E2E

> **Note:** Step 67 is a **proposed, user-approved scope** grounded in the Phase 2 roadmap objectives (`About/Part5.md` realtime streaming / WebSocket integration and `About/Part7.md` collaborative multi-agent & shared memory pillars), not an authoritative numbered-step specification.

## 1. Overview
Step 67 wires Step 65's durable agent handoffs into OrynX's existing JWT-authenticated, tenant-isolated STOMP WebSocket infrastructure in `orchestrator-service` and adds a live cross-service E2E suite verifying Steps 65, 66, and 67 together over the existing Docker Compose stack.

## 2. STOMP Destinations & Security
Reuses `WebSocketConfig`, `WebSocketAuthChannelInterceptor`, `WebSocketOutboundAuthChannelInterceptor`, and `WorkflowEventPublisher`:
- **Workflow-scoped topic:** `/topic/workflows/{workflowId}/agent-messages`
  - Subscription authorized in `WebSocketAuthChannelInterceptor` only when `workflowRepository.findByIdAndUserId(workflowId, principal.getUserId())` matches the authenticated JWT `userId`.
  - Cross-tenant subscriptions, global `/topic/agent-messages` subscriptions, and client STOMP `SEND` frames are rejected with `MessageDeliveryException`.
- **User-scoped queue:** `/user/queue/agent-messages`
  - Delivers handoffs only to the owning authenticated principal.

## 3. Transactional & Payload Guarantees
- **Post-commit delivery:** `WorkflowEventPublisher.publishAgentMessage` defers STOMP emission via `TransactionSynchronization.afterCommit()` when invoked inside an active transaction, so rolled-back handoffs never emit WebSocket frames.
- **No duplicate frames on retry:** `ExecutionEventConsumer.emitAgentHandoffs` invokes `publishAgentMessage` strictly inside `if (inserted > 0)` (after `AgentMessageRepository.insertIfAbsent` succeeds), ensuring duplicate/retried `task-completed` deliveries emit zero additional frames.
- **Sanitized contract:** Emits only `AgentMessageResponse` (already redacted via `ObservabilitySanitizer`, without internal `userId` or raw secret fields).

## 4. Verification
- **PostgreSQL & STOMP tests:** `services/orchestrator-service/src/test/java/com/orynx/orchestrator/agent/Step67RealtimeAgentHandoffStreamingPostgreSqlTest.java`
- **Live Cross-Service E2E:** `scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs`
  ```bash
  ORYNX_E2E_GATEWAY_URL=http://localhost:8080 \
  ORYNX_E2E_ALLOW_LOCALHOST=true \
  node --test scripts/e2e/step67-phase2-agents-memory.e2e.test.mjs
  ```
