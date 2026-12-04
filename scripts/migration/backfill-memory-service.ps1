param(
    [switch]$Apply,
    [int]$BatchSize = 500,
    [string]$PgHost = $(if ($env:PGHOST) { $env:PGHOST } else { "localhost" }),
    [string]$PgPort = $(if ($env:PGPORT) { $env:PGPORT } else { "5432" }),
    [string]$PgDb = $(if ($env:PGDATABASE) { $env:PGDATABASE } else { "orynx" }),
    [string]$PgUser = $(if ($env:PGUSER) { $env:PGUSER } else { "orynx" })
)

$ErrorActionPreference = "Stop"

if ($BatchSize -lt 1) {
    throw "BatchSize must be a positive integer."
}

$Mode = if ($Apply) { "apply" } else { "dry-run" }

function Invoke-Psql([string]$Sql) {
    $out = & psql -h $PgHost -p $PgPort -U $PgUser -d $PgDb -v ON_ERROR_STOP=1 -At -F "|" -c $Sql
    if ($LASTEXITCODE -ne 0) {
        throw "psql failed with exit code $LASTEXITCODE"
    }
    return ($out | Out-String).Trim()
}

Write-Output "=== Memory Service Backfill ($Mode) ==="
Write-Output "Target DB: ${PgHost}:${PgPort}/${PgDb} (user=${PgUser}, batch_size=${BatchSize})"

$ValidPredicate = "s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> '' AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL"

$audit = (Invoke-Psql "SELECT COUNT(*), COUNT(*) FILTER (WHERE $ValidPredicate), COUNT(*) FILTER (WHERE ($ValidPredicate) IS NOT TRUE) FROM organizational_memory_entries s;").Split("|")
$existingTgt = Invoke-Psql "SELECT COUNT(*) FROM memory_service_entries;"

Write-Output "Source total=$($audit[0]), valid=$($audit[1]), invalid_skipped=$($audit[2])"
Write-Output "Target existing rows=$existingTgt"

if (-not $Apply) {
    $dryReconSql = @"
SELECT
  (SELECT COUNT(*) FROM organizational_memory_entries s LEFT JOIN memory_service_entries t ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key WHERE ($ValidPredicate) AND t.id IS NULL),
  (SELECT COUNT(*) FROM organizational_memory_entries s JOIN memory_service_entries t ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key WHERE ($ValidPredicate) AND (t.value_json IS DISTINCT FROM s.value_json OR t.tags_json IS DISTINCT FROM s.tags_json OR t.source_agent_key IS DISTINCT FROM s.source_agent_key OR t.source_execution_id IS DISTINCT FROM s.source_execution_id OR t.expires_at IS DISTINCT FROM s.expires_at OR t.version IS DISTINCT FROM s.version)),
  (SELECT COUNT(*) FROM organizational_memory_entries s JOIN memory_service_entries t ON t.id = s.id WHERE ($ValidPredicate) AND (t.user_id IS DISTINCT FROM s.user_id OR t.scope IS DISTINCT FROM s.scope OR t.scope_key IS DISTINCT FROM s.scope_key OR t.memory_key IS DISTINCT FROM s.memory_key));
"@
    $dryRecon = (Invoke-Psql $dryReconSql).Split("|")
    $pending = $dryRecon[0]
    $dryMismatched = $dryRecon[1]
    $dryIdConflicts = $dryRecon[2]
    Write-Output "Dry-run complete. Pending rows to backfill: $pending, mismatched_rows=$dryMismatched, id_conflicts=$dryIdConflicts. No rows written."
    exit 0
}

[long]$lastId = 0
$batchNum = 0
while ($true) {
    $sql = @"
WITH batch AS (
  SELECT s.id, s.user_id, s.scope, s.scope_key, s.memory_key, s.value_json, s.tags_json,
         s.source_agent_key, s.source_execution_id, s.expires_at, s.version, s.created_at, s.updated_at
  FROM organizational_memory_entries s
  WHERE s.id > $lastId
    AND ($ValidPredicate)
  ORDER BY s.id ASC
  LIMIT $BatchSize
),
ins AS (
  INSERT INTO memory_service_entries (
    id, user_id, scope, scope_key, memory_key, value_json, tags_json,
    source_agent_key, source_execution_id, expires_at, version, created_at, updated_at
  )
  SELECT id, user_id, scope, scope_key, memory_key, value_json, tags_json,
         source_agent_key, source_execution_id, expires_at, version, created_at, updated_at
  FROM batch
  ON CONFLICT DO NOTHING
)
SELECT COALESCE(MAX(id), 0) FROM batch;
"@
    $maxId = [long](Invoke-Psql $sql)
    if ($maxId -eq 0) {
        break
    }
    $batchNum++
    $lastId = $maxId
    Write-Output "Processed batch #$batchNum (cursor id=$lastId)"
}

Invoke-Psql "SELECT setval(pg_get_serial_sequence('memory_service_entries', 'id'), COALESCE((SELECT MAX(id) FROM memory_service_entries), 1), (SELECT EXISTS (SELECT 1 FROM memory_service_entries)));" | Out-Null

$finalTgt = Invoke-Psql "SELECT COUNT(*) FROM memory_service_entries;"
$reconSql = @"
SELECT
  (SELECT COUNT(*) FROM organizational_memory_entries s LEFT JOIN memory_service_entries t ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> '' AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL AND t.id IS NULL),
  (SELECT COUNT(*) FROM organizational_memory_entries s JOIN memory_service_entries t ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> '' AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL AND (t.value_json IS DISTINCT FROM s.value_json OR t.tags_json IS DISTINCT FROM s.tags_json OR t.source_agent_key IS DISTINCT FROM s.source_agent_key OR t.source_execution_id IS DISTINCT FROM s.source_execution_id OR t.expires_at IS DISTINCT FROM s.expires_at OR t.version IS DISTINCT FROM s.version)),
  (SELECT COUNT(*) FROM organizational_memory_entries s JOIN memory_service_entries t ON t.id = s.id WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> '' AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL AND (t.user_id IS DISTINCT FROM s.user_id OR t.scope IS DISTINCT FROM s.scope OR t.scope_key IS DISTINCT FROM s.scope_key OR t.memory_key IS DISTINCT FROM s.memory_key));
"@
$recon = (Invoke-Psql $reconSql).Split("|")
$missing = $recon[0]
$mismatched = $recon[1]
$idConflicts = $recon[2]

Write-Output "Backfill complete. Target total=$finalTgt, missing_valid_rows=$missing, mismatched_rows=$mismatched, id_conflicts=$idConflicts"
if ($missing -ne "0" -or $mismatched -ne "0") {
    throw "Reconciliation failed (missing=$missing, mismatched=$mismatched, id_conflicts=$idConflicts)"
}
