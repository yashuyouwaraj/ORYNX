#!/usr/bin/env bash
set -euo pipefail

# Repeatable, restart-safe backfill from organizational_memory_entries -> memory_service_entries.
# Defaults to --dry-run. Source table organizational_memory_entries is never modified or deleted.

MODE="dry-run"
BATCH_SIZE="${BATCH_SIZE:-500}"
PG_HOST="${PGHOST:-localhost}"
PG_PORT="${PGPORT:-5432}"
PG_DB="${PGDATABASE:-orynx}"
PG_USER="${PGUSER:-orynx}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --apply)
      MODE="apply"
      shift
      ;;
    --dry-run)
      MODE="dry-run"
      shift
      ;;
    --batch-size)
      if [[ $# -lt 2 ]]; then
        echo "ERROR: --batch-size requires an argument" >&2
        exit 1
      fi
      BATCH_SIZE="$2"
      shift 2
      ;;
    *)
      echo "Unknown option: $1" >&2
      echo "Usage: $0 [--dry-run|--apply] [--batch-size N]" >&2
      exit 1
      ;;
  esac
done

if ! [[ "$BATCH_SIZE" =~ ^[0-9]+$ ]] || [[ "$BATCH_SIZE" -lt 1 ]]; then
  echo "ERROR: --batch-size must be a positive integer" >&2
  exit 1
fi

run_psql() {
  psql -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -At -F '|' -c "$1"
}

echo "=== Memory Service Backfill ($MODE) ==="
echo "Target DB: ${PG_HOST}:${PG_PORT}/${PG_DB} (user=${PG_USER}, batch_size=${BATCH_SIZE})"

VALID_PREDICATE="s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> '' AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL"

AUDIT_ROW=$(run_psql "
SELECT
  COUNT(*),
  COUNT(*) FILTER (WHERE ${VALID_PREDICATE}),
  COUNT(*) FILTER (WHERE (${VALID_PREDICATE}) IS NOT TRUE)
FROM organizational_memory_entries s;
")
IFS='|' read -r TOTAL_SRC VALID_SRC INVALID_SRC <<< "$AUDIT_ROW"
EXISTING_TGT=$(run_psql "SELECT COUNT(*) FROM memory_service_entries;")

echo "Source total=${TOTAL_SRC}, valid=${VALID_SRC}, invalid_skipped=${INVALID_SRC}"
echo "Target existing rows=${EXISTING_TGT}"

if [[ "$MODE" == "dry-run" ]]; then
  DRY_RECON=$(run_psql "
    SELECT
      (SELECT COUNT(*)
       FROM organizational_memory_entries s
       LEFT JOIN memory_service_entries t
         ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
       WHERE (${VALID_PREDICATE})
         AND t.id IS NULL),
      (SELECT COUNT(*)
       FROM organizational_memory_entries s
       JOIN memory_service_entries t
         ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
       WHERE (${VALID_PREDICATE})
         AND (t.value_json IS DISTINCT FROM s.value_json
              OR t.tags_json IS DISTINCT FROM s.tags_json
              OR t.source_agent_key IS DISTINCT FROM s.source_agent_key
              OR t.source_execution_id IS DISTINCT FROM s.source_execution_id
              OR t.expires_at IS DISTINCT FROM s.expires_at
              OR t.version IS DISTINCT FROM s.version)),
      (SELECT COUNT(*)
       FROM organizational_memory_entries s
       JOIN memory_service_entries t ON t.id = s.id
       WHERE (${VALID_PREDICATE})
         AND (t.user_id IS DISTINCT FROM s.user_id OR t.scope IS DISTINCT FROM s.scope
              OR t.scope_key IS DISTINCT FROM s.scope_key OR t.memory_key IS DISTINCT FROM s.memory_key));
  ")
  IFS='|' read -r PENDING DRY_MISMATCHED DRY_ID_CONFLICTS <<< "$DRY_RECON"
  echo "Dry-run complete. Pending rows to backfill: ${PENDING}, mismatched_rows=${DRY_MISMATCHED}, id_conflicts=${DRY_ID_CONFLICTS}. No rows written."
  exit 0
fi

LAST_ID=0
BATCH_NUM=0
while true; do
  MAX_ID=$(run_psql "
    WITH batch AS (
      SELECT s.id, s.user_id, s.scope, s.scope_key, s.memory_key, s.value_json, s.tags_json,
             s.source_agent_key, s.source_execution_id, s.expires_at, s.version, s.created_at, s.updated_at
      FROM organizational_memory_entries s
      WHERE s.id > ${LAST_ID}
        AND (${VALID_PREDICATE})
      ORDER BY s.id ASC
      LIMIT ${BATCH_SIZE}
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
  ")

  if [[ "$MAX_ID" == "0" ]]; then
    break
  fi
  BATCH_NUM=$((BATCH_NUM + 1))
  LAST_ID="$MAX_ID"
  echo "Processed batch #${BATCH_NUM} (cursor id=${LAST_ID})"
done

run_psql "
SELECT setval(
  pg_get_serial_sequence('memory_service_entries', 'id'),
  COALESCE((SELECT MAX(id) FROM memory_service_entries), 1),
  (SELECT EXISTS (SELECT 1 FROM memory_service_entries))
);
" >/dev/null

FINAL_TGT=$(run_psql "SELECT COUNT(*) FROM memory_service_entries;")
RECON_ROW=$(run_psql "
  SELECT
    (SELECT COUNT(*)
     FROM organizational_memory_entries s
     LEFT JOIN memory_service_entries t
       ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
     WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
       AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> ''
       AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL
       AND t.id IS NULL),
    (SELECT COUNT(*)
     FROM organizational_memory_entries s
     JOIN memory_service_entries t
       ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
     WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
       AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> ''
       AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL
       AND (t.value_json IS DISTINCT FROM s.value_json
            OR t.tags_json IS DISTINCT FROM s.tags_json
            OR t.source_agent_key IS DISTINCT FROM s.source_agent_key
            OR t.source_execution_id IS DISTINCT FROM s.source_execution_id
            OR t.expires_at IS DISTINCT FROM s.expires_at
            OR t.version IS DISTINCT FROM s.version)),
    (SELECT COUNT(*)
     FROM organizational_memory_entries s
     JOIN memory_service_entries t ON t.id = s.id
     WHERE s.user_id IS NOT NULL AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
       AND s.scope_key IS NOT NULL AND s.scope_key <> '' AND s.memory_key IS NOT NULL AND s.memory_key <> ''
       AND s.value_json IS NOT NULL AND s.version IS NOT NULL AND s.created_at IS NOT NULL AND s.updated_at IS NOT NULL
       AND (t.user_id IS DISTINCT FROM s.user_id OR t.scope IS DISTINCT FROM s.scope
            OR t.scope_key IS DISTINCT FROM s.scope_key OR t.memory_key IS DISTINCT FROM s.memory_key));
")
IFS='|' read -r MISSING MISMATCHED ID_CONFLICTS <<< "$RECON_ROW"

echo "Backfill complete. Target total=${FINAL_TGT}, missing_valid_rows=${MISSING}, mismatched_rows=${MISMATCHED}, id_conflicts=${ID_CONFLICTS}"
if [[ "$MISSING" != "0" || "$MISMATCHED" != "0" ]]; then
  echo "ERROR: Reconciliation failed (missing=${MISSING}, mismatched=${MISMATCHED}, id_conflicts=${ID_CONFLICTS})" >&2
  exit 2
fi
