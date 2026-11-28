# OrynX Multi-Instance Execution Plane (Step 35)

## 1. Architecture Overview

Step 35 establishes an operationally coherent, measurable, and testable **Multi-Instance Execution Plane** for `execution-service` while preserving OrynX's authoritative PostgreSQL lease/fencing and transactional outbox guarantees:

- **Declarative Kafka Topic Provisioning** (`ExecutionKafkaTopologyConfig`, `ExecutionKafkaTopicProperties`) explicitly declares all 8 execution-plane topics and their 8 `.DLT` topics via Spring Kafka `KafkaAdmin.NewTopics` — eliminating reliance on accidental single-partition auto-creation.
- **Partition-Aware Competing Consumers**: Multiple `execution-service` instances join the same configurable consumer group (`execution-service`, concurrency `2` per instance by default) against multi-partition topics (`6` partitions by default), allowing 2–3 instances to process independent workflows concurrently.
- **Database Ownership & Generation Fencing Remain Authoritative**: Kafka consumer groups distribute work and trigger rebalances, but PostgreSQL (`workflow_execution_coordination` leases, monotonic `generation` fencing tokens, `workflow_task_checkpoints`, and `execution_outbox_events` per-aggregate sequencing) remains the sole source of execution correctness.
- **Stable Instance Identity** (`ExecutionInstanceIdentity`): Configurable via `ORYNX_EXECUTION_INSTANCE_ID` (falling back to sanitized `<hostname>-<shortUuid>`), shared across execution leases, heartbeats, recovery scanning, outbox relay claims, and rebalance logs.

---

## 2. Declarative Kafka Topics & Partition Strategy

| Topic | Role | Partition Key | Ordering Domain | Default Partitions (Local) | Default RF (Local) |
|---|---|---|---|---|---|
| `workflow-execution` (+ `.DLT`) | Orchestrator -> Execution dispatch | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `workflow-cancelled` (+ `.DLT`) | Orchestrator -> Execution cancel | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `workflow-paused` (+ `.DLT`) | Orchestrator -> Execution pause | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `workflow-resumed` (+ `.DLT`) | Orchestrator -> Execution resume | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `task-started` (+ `.DLT`) | Execution -> Orchestrator task start | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `task-completed` (+ `.DLT`) | Execution -> Orchestrator task finish | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `workflow-completed` (+ `.DLT`) | Execution -> Orchestrator completion | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |
| `workflow-execution-paused` (+ `.DLT`) | Execution -> Orchestrator pause ack | `workflowId` | Per-workflow | `6` (`.DLT`: `3`) | `1` |

- **What Kafka guarantees**: Order within a single partition for records sharing the same `workflowId` key; partition assignment across active group members.
- **What Kafka does NOT guarantee**: Global ordering across topics or workflows, exactly-once execution across crashes/rebalances, or immediate in-JVM interruption across separate instances.
- **What the application guarantees**: Atomic lease acquisition & reclaim (`workflow_execution_coordination`), monotonic `generation` fencing (`StaleWorkerExecutionException`), durable per-task checkpointing, per-workflow outbox sequencing (`aggregate_sequence` + `DEAD_LETTERED` head-of-line barrier), and cross-topic race tolerance in `ExecutionEventConsumer`.

### Local vs Production Broker Prerequisites
- **Local Docker Compose**: Single Kafka broker (`replication-factor=1`, `execution-partitions=6`, `consumer.concurrency=2`).
- **Production Kafka**: Minimum 3 brokers with `ORYNX_EXECUTION_KAFKA_TOPICS_REPLICATION_FACTOR=3`, `min.insync.replicas=2`, and `execution-partitions >= (max_execution_instances * consumer.concurrency)`.
- **Startup Verification**: `ExecutionKafkaTopologyConfig.verifyTopology` checks broker metadata on startup. If `actualPartitions < consumer.concurrency`, it logs a warning and increments `orynx_execution_kafka_topology_warnings_total{reason="concurrency_exceeds_partitions"}`. If broker verification fails, behavior is controlled by `ORYNX_EXECUTION_KAFKA_TOPICS_FAIL_FAST` (`false` by default for resilient boot; `true` for strict fail-fast).

---

## 3. Rebalance Handling, Ownership & Failure Behavior

- `ExecutionConsumerRebalanceListener` observes `onPartitionsAssigned`, `onPartitionsRevokedBeforeCommit`, and `onPartitionsLost`, updating `orynx_execution_kafka_assigned_partitions{topic=...}` and `orynx_execution_kafka_rebalances_total{event=...}`.
- **Safe Acknowledgment**: `ExecutionRequestConsumer` uses `manual_immediate` acknowledgment and acknowledges ONLY after safe lease rejection (duplicate) or safe hand-off to the worker pool. On `WorkerQueueFullException` or dispatch error, it releases the lease and throws WITHOUT acknowledging so Kafka applies backpressure/redelivery.
- **Rebalance Safety**: Rebalance callbacks never blindly commit offsets or clear DB leases. Any in-flight worker thread whose lease expires or is reclaimed by a peer is aborted via heartbeat rejection or fenced DB write (`StaleWorkerExecutionException`).
- **Control Signals Across Instances**: `workflow-cancelled`, `workflow-paused`, and `workflow-resumed` use shared consumer group `execution-service` so signals are durably applied to PostgreSQL (`markCancelledFenced` / `markPausedFenced` / `markResumedFenced`) even if a different instance owns the active JVM worker thread; the running worker observes the DB state on its next heartbeat or checkpoint boundary.

---

## 4. Multi-Instance Docker Compose Topology

The default single-instance topology (`docker compose up -d`) is preserved unchanged. To run **two distinguishable execution instances** (`execution-service` and `execution-service-2`):

```bash
# Start core stack with 2 execution-service instances
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml up -d

# Start with full observability stack (Prometheus scrapes execution-service:9100 and execution-service-2:9100)
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml --profile observability up -d

# Safe teardown (preserves PostgreSQL, Kafka, and Redis volumes)
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml down
```

---

## 5. Observability: Metrics, Dashboards & Alerts

All new metrics use strictly bounded labels (no `workflowId`, `taskId`, `userId`, or raw payloads); Prometheus distinguishes instances via its native `instance` target label:

- `orynx_execution_kafka_assigned_partitions{topic}` — currently assigned partitions on this instance
- `orynx_execution_kafka_rebalances_total{event="assigned|revoked|lost"}` — rebalance callback count
- `orynx_execution_kafka_topology_warnings_total{reason}` — topology/provisioning warnings
- `orynx_execution_lease_acquisitions_total{outcome="acquired|reclaimed|rejected"}` — lease outcomes
- `orynx_execution_lease_heartbeats_total{outcome="succeeded|fenced"}` — heartbeat outcomes
- `orynx_execution_recovery_attempts_total{outcome="reclaimed|failed_max_attempts|skipped"}` — recovery outcomes

**Dashboard**: `monitoring/grafana/dashboards/orynx-workflow-execution.json` (Panels 9 & 10).  
**Alerts**: `ExecutionConsumerRebalanceStorm`, `ExecutionNoPartitionsAssigned`, `ExecutionStaleWorkerFencingDetected` in `monitoring/prometheus/rules/alert-rules.yml` (verified by `monitoring/prometheus/tests/rules-test.yml`).

---

## 6. Known Limitations

1. **In-JVM Control Interruption Latency**: When a `workflow-cancelled` or `workflow-paused` partition is assigned to a different instance than the one executing the workflow, DB fencing applies immediately while in-JVM thread interruption waits for the next heartbeat (`orynx.execution.worker.heartbeat-interval-seconds`, default 30s) or task checkpoint.
2. **Whole-Workflow Execution Unit**: Ownership and leases remain per-workflow (not per-task).
3. **At-Least-Once External HTTP_CALL**: If an instance crashes after an external HTTP call completes but before its task checkpoint commits, peer recovery may re-execute that HTTP task.
4. **Gateway Admin Routing**: In the multi-execution Compose overlay, `gateway-service` routes `/api/v1/admin/outbox/execution/**` to `EXECUTION_SERVICE_URL` (`http://execution-service:8084`). Because all instances share the same PostgreSQL outbox tables, admin inspection/replay covers all workflows, but admin API availability depends on `execution-service` unless fronted by a load balancer.
5. **Drain Mode Alert Interaction**: When an instance is intentionally placed in fail-closed drain mode (`ORYNX_EXECUTION_OUTBOX_WRITE_ENABLED=false`), `ExecutionRequestConsumer` does not auto-start and `orynx_execution_kafka_assigned_partitions{topic="workflow-execution"}` remains `0`, which will trigger `ExecutionNoPartitionsAssigned` as an expected drain-mode reminder.
6. **Live Multi-Container Drill**: Automated verification in Step 35 uses real EmbeddedKafka (6 partitions) + real PostgreSQL 17 Testcontainers with two independent execution instances; full live multi-container Docker Compose chaos drills are documented for operational validation separately.
