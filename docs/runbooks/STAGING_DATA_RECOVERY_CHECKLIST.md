# ORYNX Staging Data Recovery Checklist

The staged Kubernetes manifests use single-replica foundations:

- PostgreSQL 17.
- Redis 7 with AOF.
- Kafka 3.7.0 with one KRaft broker.

These configurations are **staging capacity foundations, not high availability**.
Do not treat pod restart persistence as a backup or a replacement for restore drills.

## Single-node operating targets

- RPO and RTO values are operator policy targets until a drill measures them.
- Recommended initial staging RPO: PostgreSQL no more than 24 hours of loss;
  Redis/Kafka recovery within the operator-approved workload tolerance.
- Recommended initial staging RTO: PostgreSQL and application restoration within
  60 minutes for a planned restore drill.
- Recommended PostgreSQL backup frequency: daily, plus before migrations.
- Recommended retention: 14 days, preserving at least the latest 7 backups.
- Backups require separate storage; do not store only inside the PostgreSQL
  node/PVC.
- Node loss, node replacement, or StorageClass loss may lose or delay recovery;
  no node-level HA is implied.

## Storage inputs

Record before deployment:

| Service | Current claim | Required operator decision |
|---|---:|---|
| PostgreSQL | 5Gi | Storage class, capacity headroom, expansion policy, snapshot/backup |
| Redis | 2Gi | Storage class, AOF persistence, retention and recovery objective |
| Kafka | 5Gi | Storage class, topic retention, broker data, outbox recovery behavior |

No storage class is currently pinned in the manifests. Confirm the cluster
default or supply an approved class for every PVC.

## PostgreSQL

- RPO: operator-approved maximum acceptable lost transaction interval.
- RTO: operator-approved time to restore into a verified database.
- Frequency: define backup cadence and retention.
- Backup command:
  `.\scripts\dr\pg-backup.ps1 -Container <postgres-container> -Database orynx -User postgres -OutDir .\backups\postgres`
- Verify every backup with `.\scripts\dr\pg-verify.ps1 -DumpFile <dump-file>`
- Restore only into a disposable database for the recovery drill.
- Restore to the active database only with separate explicit destructive approval.
- Preserve migrations and disjoint table ownership.
- Keep Flyway enabled, Hibernate `ddl-auto=validate`, and schema invariant checks enabled.
- Treat migration failure as stop-the-rollout; do not reset the database or delete volumes.

## Redis

- Redis AOF is enabled in the manifest.
- Confirm Redis data is required only for coordination/caching or also contains recovery-sensitive state.
- Define snapshot/AOF recovery behavior, retention, and maximum replay interval.
- Confirm fail-open/fail-closed behavior is acceptable for the staging workload.
- Back up or snapshot only through an operator-approved method.

## Kafka

- The current broker has replication factors of 1 and no controller/broker HA.
- Confirm topic retention and required replay window.
- PostgreSQL transactional outbox may preserve durable events during broker downtime.
- Confirm DLT, lag, and replay procedures with the operator.
- Do not reset consumer offsets or delete Kafka volumes as a routine rollback.

## Migration safety

1. Stop application write traffic if a migration can change live data.
2. Capture and verify a PostgreSQL backup.
3. Restore the backup in a disposable database before the first staged migration.
4. Start PostgreSQL first.
5. Start Redis and Kafka only after their storage and readiness are verified.
6. Start auth, orchestrator, execution, planning, gateway, and frontend in dependency order.
7. Fail closed on migration or schema invariant errors.
8. Do not execute a destructive restore over the active database as an automatic rollback.

## Rollback limitations

- Application rollback: restore the last compatible immutable image set.
- Configuration rollback: restore the previous approved ConfigMap and Secret state.
- Database rollback: forward-only unless a migration explicitly documents a safe reverse.
- Redis/Kafka rollback: replay and retention may be required; volume deletion is prohibited.
