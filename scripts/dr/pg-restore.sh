#!/usr/bin/env bash
# ==============================================================================
# OrynX PostgreSQL Safe Restore Script (Step 37 — Hardened)
# ==============================================================================
set -euo pipefail

CONTAINER=""
DUMP_FILE=""
TARGET_DB=""
DB_USER="postgres"
CONFIRM_DESTRUCTIVE="false"
ALLOW_PRIMARY_DB="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --container) CONTAINER="$2"; shift 2 ;;
    --dump) DUMP_FILE="$2"; shift 2 ;;
    --target-db) TARGET_DB="$2"; shift 2 ;;
    --user) DB_USER="$2"; shift 2 ;;
    --confirm-destructive) CONFIRM_DESTRUCTIVE="true"; shift ;;
    --allow-primary-db) ALLOW_PRIMARY_DB="true"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

IDENT_REGEX='^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$'
for val in "$CONTAINER" "$TARGET_DB" "$DB_USER"; do
  if [[ -z "$val" || ! "$val" =~ $IDENT_REGEX ]]; then
    echo "[REFUSED] Invalid identifier '${val}' (must match ${IDENT_REGEX})" >&2
    exit 1
  fi
done
if [[ -z "$DUMP_FILE" ]]; then
  echo "[ERROR] --dump is required." >&2
  exit 1
fi

if [[ "$CONFIRM_DESTRUCTIVE" != "true" ]]; then
  echo "[REFUSED] Destructive restore blocked by default. Re-run with --confirm-destructive after verifying target '${CONTAINER}/${TARGET_DB}'." >&2
  exit 1
fi

NORM_DB="${TARGET_DB,,}"
if [[ ( "$NORM_DB" == "orynx" || "$NORM_DB" == "postgres" || "$NORM_DB" == *prod* ) && "$ALLOW_PRIMARY_DB" != "true" ]]; then
  echo "[REFUSED] Target database '${TARGET_DB}' is protected. Pass --allow-primary-db explicitly to restore into primary/production DB." >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bash "${SCRIPT_DIR}/pg-verify.sh" --dump "$DUMP_FILE" --container "$CONTAINER"

echo "[INFO] Restoring ${DUMP_FILE} into ${CONTAINER}/${TARGET_DB}..."
docker exec -i "$CONTAINER" pg_restore -U "$DB_USER" -d "$TARGET_DB" --clean --if-exists --no-owner --no-privileges --exit-on-error < "$DUMP_FILE"
echo "[OK] Restore completed into ${CONTAINER}/${TARGET_DB}"
