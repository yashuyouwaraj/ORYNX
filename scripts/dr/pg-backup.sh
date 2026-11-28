#!/usr/bin/env bash
# ==============================================================================
# OrynX PostgreSQL Consistent Backup Script (Step 37)
# ==============================================================================
# Produces a timestamped PostgreSQL custom-format (.dump) backup, SHA-256
# checksum (.sha256), and JSON manifest (.manifest.json) without leaking credentials.
#
# Usage:
#   bash scripts/dr/pg-backup.sh --container <container> --db <dbname> --user <user> --out-dir <dir>
# ==============================================================================
set -euo pipefail

CONTAINER=""
DB_NAME="${POSTGRES_DB:-orynx}"
DB_USER="${POSTGRES_USER:-postgres}"
OUT_DIR="./backups/postgres"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --container) CONTAINER="$2"; shift 2 ;;
    --db) DB_NAME="$2"; shift 2 ;;
    --user) DB_USER="$2"; shift 2 ;;
    --out-dir) OUT_DIR="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$CONTAINER" ]]; then
  echo "[ERROR] --container is required (explicit target container avoids accidental backups)" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
TS="$(date -u +%Y%m%dT%H%M%SZ)"
BASE_NAME="orynx-${DB_NAME}-${TS}"
DUMP_FILE="${OUT_DIR}/${BASE_NAME}.dump"
SHA_FILE="${OUT_DIR}/${BASE_NAME}.sha256"
MANIFEST_FILE="${OUT_DIR}/${BASE_NAME}.manifest.json"

START_NS="$(date +%s%N 2>/dev/null || echo 0)"
docker exec "$CONTAINER" pg_dump -U "$DB_USER" -d "$DB_NAME" -Fc --no-owner --no-privileges > "$DUMP_FILE"
END_NS="$(date +%s%N 2>/dev/null || echo 0)"

if [[ ! -s "$DUMP_FILE" ]]; then
  rm -f "$DUMP_FILE"
  echo "[ERROR] Backup file is empty; aborting." >&2
  exit 1
fi

SHA256="$(sha256sum "$DUMP_FILE" | awk '{print $1}')"
echo "${SHA256}  ${BASE_NAME}.dump" > "$SHA_FILE"

SIZE_BYTES="$(wc -c < "$DUMP_FILE" | tr -d ' ')"
PG_VERSION="$(docker exec "$CONTAINER" psql -U "$DB_USER" -d "$DB_NAME" -tAc "SELECT version();" 2>/dev/null | head -n 1 | sed 's/"/\\"/g' || echo "unknown")"

cat > "$MANIFEST_FILE" <<EOF
{
  "platform": "OrynX",
  "database": "${DB_NAME}",
  "timestampUtc": "${TS}",
  "format": "pg_dump_custom",
  "dumpFile": "${BASE_NAME}.dump",
  "sha256": "${SHA256}",
  "sizeBytes": ${SIZE_BYTES},
  "postgresVersion": "${PG_VERSION}"
}
EOF

echo "[OK] Backup created: ${DUMP_FILE} (${SIZE_BYTES} bytes, sha256=${SHA256:0:12}...)"
