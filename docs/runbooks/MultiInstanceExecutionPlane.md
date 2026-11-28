# Runbook: Multi-Instance Execution Plane (Rebalance, Partition Starvation & Fencing)

## 1. What the Alert Means
- **`ExecutionConsumerRebalanceStorm`**: An `execution-service` instance is experiencing sustained Kafka consumer group rebalances (`> 0.2/s` over 5 minutes).
- **`ExecutionNoPartitionsAssigned`**: An `execution-service` instance has held `0` partitions on `workflow-execution` for more than 3 minutes.
- **`ExecutionStaleWorkerFencingDetected`**: An `execution-service` instance recorded `>= 3` stale-worker fencing aborts (`StaleWorkerExecutionException`) in 5 minutes.

## 2. User / Business Impact
- Repeated rebalances stall workflow consumption and increase duplicate delivery or lease-reclaim overhead.
- Partition starvation leaves scaled-out `execution-service` instances idle while peer instances carry all traffic.
- Repeated fencing indicates lease expiration, GC pauses, or network partitions triggering ownership takeovers between instances.

## 3. Initial Investigation Steps
1. Check container health and instance identity across all `execution-service` containers.
2. Inspect `orynx_execution_kafka_assigned_partitions{topic="workflow-execution"}` per `instance`.
3. Verify `workflow-execution` topic partition count is `>=` total consumer threads (`instances * ORYNX_EXECUTION_KAFKA_CONSUMER_CONCURRENCY`).
4. Check `orynx_execution_kafka_topology_warnings_total` for `concurrency_exceeds_partitions` or `provisioning_failed`.
5. Inspect JVM heap/GC pauses and PostgreSQL lease heartbeat failures (`orynx_execution_lease_heartbeats_total{outcome="fenced"}`).

## 4. Useful Commands
```bash
# Inspect multi-instance execution containers
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml ps execution-service execution-service-2

# Inspect Kafka topic partitions and consumer group assignment
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic workflow-execution
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group execution-service
```

## 5. Relevant Grafana Dashboards
- **OrynX Workflow Execution** (`orynx-workflow-execution.json`, Panels 9 & 10)
- **OrynX Kafka Messaging** (`orynx-kafka-messaging.json`)
- **OrynX Resilience, Workers & Recovery** (`orynx-resilience-recovery.json`)

## 6. Relevant Prometheus Queries
```promql
orynx_execution_kafka_assigned_partitions{topic="workflow-execution"}
sum by (instance, event) (rate(orynx_execution_kafka_rebalances_total[5m]))
sum by (instance, outcome) (rate(orynx_execution_lease_acquisitions_total[5m]))
sum by (instance, outcome) (rate(orynx_execution_lease_heartbeats_total[5m]))
sum by (instance) (increase(orynx_execution_fenced_total[5m]))
```

## 7. Likely Root Causes
1. Topic `workflow-execution` was auto-created with 1 partition prior to Step 35 declarative provisioning (`6` partitions).
2. `ORYNX_EXECUTION_KAFKA_CONSUMER_CONCURRENCY` multiplied by instance count exceeds topic partitions.
3. Slow task handlers or GC pauses exceeding `max.poll.interval.ms` or `lease-duration-seconds`.
4. Duplicate `ORYNX_EXECUTION_INSTANCE_ID` configured across two containers.

## 8. Safe Recovery Actions
1. Ensure every execution container has a distinct `ORYNX_EXECUTION_INSTANCE_ID` (`execution-service-1`, `execution-service-2`).
2. If `workflow-execution` has fewer partitions than required, increase partitions cleanly (additive, never destructive) or lower `ORYNX_EXECUTION_KAFKA_CONSUMER_CONCURRENCY`.
3. Perform a rolling graceful restart of the affected `execution-service` container; PostgreSQL leases and generation fencing preserve correctness during rebalance and takeover.
4. See `docs/MULTI_INSTANCE_EXECUTION.md` for full architecture and Compose overlay instructions.

## 9. Escalation Criteria
Escalate to the platform on-call engineer if:
- Rebalances persist after stabilizing container memory/GC and Kafka connectivity.
- `ExecutionNoPartitionsAssigned` persists while `workflow-execution` has >= 2 partitions and Kafka is healthy.

## 10. Verification After Recovery
1. Confirm every healthy `execution-service` instance holds `>= 1` partition on `workflow-execution` and total assigned partitions equal the topic partition count.
2. Confirm `rate(orynx_execution_kafka_rebalances_total[5m]) == 0` and `increase(orynx_execution_fenced_total[5m]) == 0`.
3. Confirm new workflows distribute across instances and reach `COMPLETED` cleanly.
