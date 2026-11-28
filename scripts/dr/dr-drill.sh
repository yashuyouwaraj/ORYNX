#!/usr/bin/env bash
# ==============================================================================
# OrynX Isolated PostgreSQL 17 Disaster Recovery Drill (Step 37)
# ==============================================================================
# Spins up ephemeral source and destination postgres:17 containers, applies
# real OrynX Flyway SQL migrations, seeds fixtures, executes backup -> verify
# -> corrupted-backup rejection check -> safe restore -> post-restore validation,
# measures actual backup & restore durations, and cleans up ONLY its own containers.
# ==============================================================================
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT_DIR="${REPO_ROOT}/scripts/dr"
TS="$(date -u +%Y%m%d%H%M%S)"
SRC_CONTAINER="orynx_dr_src_${TS}"
DST_CONTAINER="orynx_dr_dst_${TS}"
TMP_DIR="$(mktemp -d)"

cleanup() {
  docker rm -f "$SRC_CONTAINER" "$DST_CONTAINER" >/dev/null 2>&1 || true
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

echo "=== OrynX Isolated PostgreSQL 17 DR Drill (${TS}) ==="
docker run -d --name "$SRC_CONTAINER" -e POSTGRES_DB=orynx_drill -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=drill_secret postgres:17 >/dev/null
docker run -d --name "$DST_CONTAINER" -e POSTGRES_DB=orynx_drill_restore -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=drill_secret postgres:17 >/dev/null

for c in "$SRC_CONTAINER" "$DST_CONTAINER"; do
  for _ in $(seq 1 30); do
    if docker exec "$c" pg_isready -U postgres >/dev/null 2>&1; then break; fi
    sleep 1
  done
done

echo "[1/6] Applying OrynX Flyway SQL migrations (auth, orchestrator, execution) to source container..."
for sql in \
  "${REPO_ROOT}/services/auth-service/src/main/resources/db/migration/V1__init_auth_schema.sql" \
  "${REPO_ROOT}/services/auth-service/src/main/resources/db/migration/V2__add_auth_security_hardening.sql" \
  "${REPO_ROOT}/services/orchestrator-service/src/main/resources/db/migration/V1__init_orchestrator_schema.sql" \
  "${REPO_ROOT}/services/orchestrator-service/src/main/resources/db/migration/V2__add_orchestrator_outbox_events.sql" \
  "${REPO_ROOT}/services/execution-service/src/main/resources/db/migration/V1__init_execution_schema.sql" \
  "${REPO_ROOT}/services/execution-service/src/main/resources/db/migration/V2__add_execution_outbox_events.sql"; do
  docker exec -i "$SRC_CONTAINER" psql -v ON_ERROR_STOP=1 -U postgres -d orynx_drill < "$sql" >/dev/null
done

echo "[2/6] Seeding representative fixture records..."
docker exec -i "$SRC_CONTAINER" psql -v ON_ERROR_STOP=1 -U postgres -d orynx_drill <<'SQL' >/dev/null
INSERT INTO users (email, password, role, enabled) VALUES ('dr-admin@orynx.local', '$2a$10$dummyhashvalueforrecoverytestonly', 'ADMIN', TRUE);
INSERT INTO auth_role_audit (target_user_id, target_email, previous_role, new_role, initiated_by, action, reason, created_at)
VALUES (1, 'dr-admin@orynx.local', NULL, 'ADMIN', 'system:bootstrap', 'BOOTSTRAP_ADMIN', 'DR drill fixture', NOW());
INSERT INTO workflows (name, goal, status, user_id) VALUES ('dr-drill-workflow', 'Verify DR backup and restore', 'CREATED', 1);
SQL

echo "[3/6] Creating backup & verifying integrity..."
BACKUP_START="$(date +%s)"
bash "${SCRIPT_DIR}/pg-backup.sh" --container "$SRC_CONTAINER" --db orynx_drill --user postgres --out-dir "$TMP_DIR"
BACKUP_END="$(date +%s)"
DUMP_FILE="$(ls -1 "${TMP_DIR}"/*.dump | head -n 1)"
bash "${SCRIPT_DIR}/pg-verify.sh" --dump "$DUMP_FILE" --container "$SRC_CONTAINER"

echo "[4/6] Verifying safety guards (refusal without confirmation & tampered checksum rejection)..."
if bash "${SCRIPT_DIR}/pg-restore.sh" --container "$DST_CONTAINER" --dump "$DUMP_FILE" --target-db orynx_drill_restore --user postgres >/dev/null 2>&1; then
  echo "[FAIL] pg-restore succeeded without --confirm-destructive!" >&2
  exit 1
fi
cp "$DUMP_FILE" "${TMP_DIR}/tampered.dump"
cp "${DUMP_FILE%.dump}.sha256" "${TMP_DIR}/tampered.sha256"
cp "${DUMP_FILE%.dump}.manifest.json" "${TMP_DIR}/tampered.manifest.json"
printf 'corrupt' >> "${TMP_DIR}/tampered.dump"
if bash "${SCRIPT_DIR}/pg-verify.sh" --dump "${TMP_DIR}/tampered.dump" --container "$DST_CONTAINER" >/dev/null 2>&1; then
  echo "[FAIL] pg-verify failed to reject tampered dump!" >&2
  exit 1
fi
echo "[PASS] Safety guards verified (unconfirmed restore blocked; tampered dump rejected)"

echo "[5/6] Restoring verified backup into isolated destination container..."
RESTORE_START="$(date +%s)"
bash "${SCRIPT_DIR}/pg-restore.sh" --container "$DST_CONTAINER" --dump "$DUMP_FILE" --target-db orynx_drill_restore --user postgres --confirm-destructive
RESTORE_END="$(date +%s)"

echo "[6/6] Validating restored schema, tables, indexes, and fixture records..."
USERS_CNT="$(docker exec "$DST_CONTAINER" psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM users WHERE email='dr-admin@orynx.local' AND role='ADMIN';")"
AUDIT_CNT="$(docker exec "$DST_CONTAINER" psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM auth_role_audit WHERE action='BOOTSTRAP_ADMIN';")"
WF_CNT="$(docker exec "$DST_CONTAINER" psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM workflows WHERE name='dr-drill-workflow';")"
UQ_IDX="$(docker exec "$DST_CONTAINER" psql -U postgres -d orynx_drill_restore -tAc "SELECT COUNT(*) FROM pg_indexes WHERE indexname='uq_users_email_lower';")"

if [[ "$USERS_CNT" != "1" || "$AUDIT_CNT" != "1" || "$WF_CNT" != "1" || "$UQ_IDX" != "1" ]]; then
  echo "[FAIL] Post-restore validation mismatch: users=$USERS_CNT audit=$AUDIT_CNT workflows=$WF_CNT uq_idx=$UQ_IDX" >&2
  exit 1
fi

echo "=== DR DRILL PASSED ==="
echo "Measured backup duration:  $((BACKUP_END - BACKUP_START))s"
echo "Measured restore duration: $((RESTORE_END - RESTORE_START))s"
echo "Verified records: users=${USERS_CNT}, auth_role_audit=${AUDIT_CNT}, workflows=${WF_CNT}, uq_users_email_lower=${UQ_IDX}"
