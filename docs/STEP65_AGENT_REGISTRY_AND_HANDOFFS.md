# OrynX Step 65 — Agent Identity Registry, DAG Assignment & Durable Handoffs

## 1. Overview
Step 65 introduces the Phase 2 backend foundation for first-class **Agent identity** and **durable Kafka-backed agent-to-agent handoffs** on top of OrynX's existing DAG execution engine, Capability Registry, and transactional outbox relay.

## 2. Schema (`V12__add_agents_and_agent_messages.sql`)
- **`agents`**: Tenant-scoped (`user_id`) agent registry with `UNIQUE (user_id, agent_key)`, `display_name`, `role`, `status` (`ACTIVE` | `DISABLED`), optional `allowed_capabilities_json`, `metadata_json`, optimistic locking `version`, and timestamps.
- **`workflow_tasks.agent_key` & `workflow_execution_tasks.agent_key`**: Nullable `VARCHAR(64)` columns preserving 100% backward compatibility for unassigned workflows.
- **`agent_messages`**: Durable append-only handoff audit log (`user_id`, `workflow_id`, `execution_id`, `generation`, `from_agent_key`, `to_agent_key`, `source_task_key`, `target_task_key`, `message_type = 'HANDOFF'`, sanitized `payload_json`, `correlation_id`, `UNIQUE (idempotency_key)`).
- Schema invariants verified on startup in `OrchestratorSchemaInvariantVerifier`.

## 3. REST & Event Contracts
- **Agent Registry (`/api/v1/agents`, routed via `gateway-service` `orchestrator-agents`):**
  - `POST /api/v1/agents` (`201 Created`)
  - `GET /api/v1/agents` (`200 OK`, paginated, optional `status` filter)
  - `GET /api/v1/agents/{agentId}` (`200 OK` / `404 Not Found` on cross-tenant access)
  - `PATCH /api/v1/agents/{agentId}` (`200 OK`)
  - `DELETE /api/v1/agents/{agentId}` (`204 No Content`, or `409 Conflict` if referenced by existing `workflow_tasks`—disable via `PATCH` instead)
- **Execution Handoff Query:**
  - `GET /api/v1/workflows/{workflowId}/executions/{executionId}/agent-messages` (`200 OK` / `404 Not Found` on cross-tenant access)
- **Kafka Topic & Outbox:**
  - Topic `agent-messages` (plus `agent-messages.DLT`) declared in `ExecutionKafkaTopologyConfig`.
  - Emitted atomically with `agent_messages` via `OutboxWriter` -> `orchestrator_outbox_events` -> `OrchestratorOutboxRelay`, using a distinct `AGENT_MESSAGE` aggregate (`agent-exec:<executionId>`) so handoff retries never head-of-line block workflow control events, while partitioning Kafka records by `executionId` for per-execution ordering.

## 4. Security & Idempotency
- Strict `userId` ownership isolation across all endpoints (`404` on cross-tenant access).
- `allowedCapabilities` validated against active entries in `CapabilityRepository` (no parallel capability registry).
- Rejects `{{secret:...}}` placeholders and sensitive metadata keys (`password`, `secret`, `token`, `apiKey`, etc.); handoff `payloadJson` is redacted via `ObservabilitySanitizer`.
- Duplicate `task-completed` deliveries are idempotent via `INSERT ... ON CONFLICT (idempotency_key) DO NOTHING` (`exec:<executionId>:gen:<generation>:from:<sourceTaskKey>:to:<targetTaskKey>`), enqueueing to the outbox only when `inserted > 0`.
