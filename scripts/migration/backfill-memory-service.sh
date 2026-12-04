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

AUDIT_ROW=$(run_psql "
SELECT
  COUNT(*),
  COUNT(*) FILTER (WHERE scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND scope_key <> '' AND memory_key <> '' AND value_json IS NOT NULL),
  COUNT(*) FILTER (WHERE NOT (scope IN ('ORG','WORKFLOW','AGENT','EXECUTION') AND scope_key <> '' AND memory_key <> '' AND value_json IS NOT NULL))
FROM organizational_memory_entries;
")
IFS='|' read -r TOTAL_SRC VALID_SRC INVALID_SRC <<< "$AUDIT_ROW"
EXISTING_TGT=$(run_psql "SELECT COUNT(*) FROM memory_service_entries;")

echo "Source total=${TOTAL_SRC}, valid=${VALID_SRC}, invalid_skipped=${INVALID_SRC}"
echo "Target existing rows=${EXISTING_TGT}"

if [[ "$MODE" == "dry-run" ]]; then
  PENDING=$(run_psql "
    SELECT COUNT(*)
    FROM organizational_memory_entries s
    LEFT JOIN memory_service_entries t
      ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
    WHERE s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
      AND s.scope_key <> '' AND s.memory_key <> '' AND s.value_json IS NOT NULL
      AND t.id IS NULL;
  ")
  echo "Dry-run complete. Pending rows to backfill: ${PENDING}. No rows written."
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
        AND s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
        AND s.scope_key <> '' AND s.memory_key <> '' AND s.value_json IS NOT NULL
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
MISSING=$(run_psql "
  SELECT COUNT(*)
  FROM organizational_memory_entries s
  LEFT JOIN memory_service_entries t
    ON t.user_id = s.user_id AND t.scope = s.scope AND t.scope_key = s.scope_key AND t.memory_key = s.memory_key
  WHERE s.scope IN ('ORG','WORKFLOW','AGENT','EXECUTION')
    AND s.scope_key <> '' AND s.memory_key <> '' AND s.value_json IS NOT NULL
    AND t.id IS NULL;
")

echo "Backfill complete. Target total=${FINAL_TGT}, missing_valid_rows=${MISSING}"
if [[ "$MISSING" != "0" ]]; then
  echo "ERROR: Reconciliation found ${MISSING} missing valid rows" >&2
  exit 2
fi
