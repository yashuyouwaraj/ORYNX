# Runbook: PostgreSQL Backup, Restore & Disaster Recovery

## 1. Creating a Consistent Backup
```powershell
.\scripts\dr\pg-backup.ps1 -Container <postgres-container> -Database orynx -User postgres -OutDir .\backups\postgres
# Linux/macOS:
bash scripts/dr/pg-backup.sh --container <postgres-container> --db orynx --user postgres --out-dir ./backups/postgres
```
Outputs: `.dump` (PostgreSQL custom format), `.sha256`, and `.manifest.json`.

## 2. Verifying Backup Integrity (Read-Only)
```powershell
.\scripts\dr\pg-verify.ps1 -DumpFile .\backups\postgres\orynx-orynx-<ts>.dump
```
Verifies SHA-256 checksum, manifest existence, and `pg_restore --list` TOC entries.

## 3. Backup Retention Pruning
```powershell
# Preview first:
.\scripts\dr\pg-retention.ps1 -BackupDir .\backups\postgres -KeepMin 7 -MaxAgeDays 14 -DryRun
```

## 4. Safe Restoration Procedure
1. **Stop write traffic** (stop `auth-service`, `orchestrator-service`, `execution-service` before restoring the primary DB).
2. **Verify backup** with `pg-verify`.
3. **Restore** into an isolated test DB first to confirm contents, then into target DB with explicit confirmation flags:
   ```powershell
   .\scripts\dr\pg-restore.ps1 -Container <postgres-container> -DumpFile <file.dump> `
     -TargetDatabase orynx -User postgres -ConfirmDestructive -AllowPrimaryDb
   ```
4. **Recovery Order**: PostgreSQL -> Redis & Kafka -> `auth-service` -> `orchestrator-service` -> `execution-service` -> `planning-service` -> `gateway-service` -> `frontend`.
5. **Post-Restore Verification**: Confirm Flyway `SchemaInvariantVerifier` logs pass on startup, check outbox lag via `/api/v1/admin/outbox/**`, and run `scripts/smoke/smoke-test`.

## 5. Repeatable Isolated DR Drill
```powershell
.\scripts\dr\dr-drill.ps1
# Linux/macOS:
bash scripts/dr/dr-drill.sh
```
Spins up ephemeral `postgres:17` containers, applies all Flyway migrations, seeds fixtures, backs up, verifies tamper rejection, restores, validates rows/indexes, reports measured backup & restore times, and cleans up only its own containers.
