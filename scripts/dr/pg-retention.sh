#!/usr/bin/env bash
# ==============================================================================
# OrynX PostgreSQL Backup Retention Utility (Step 37 — Hardened)
# ==============================================================================
set -euo pipefail

BACKUP_DIR="./backups/postgres"
KEEP_MIN=7
MAX_AGE_DAYS=14
DRY_RUN="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dir) BACKUP_DIR="$2"; shift 2 ;;
    --keep-min) KEEP_MIN="$2"; shift 2 ;;
    --max-age-days) MAX_AGE_DAYS="$2"; shift 2 ;;
    --dry-run) DRY_RUN="true"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ ! -d "$BACKUP_DIR" ]]; then
  echo "[INFO] Backup directory does not exist: $BACKUP_DIR (nothing to prune)"
  exit 0
fi

CANON_DIR="$(cd "$BACKUP_DIR" && pwd -P)"
mapfile -t DUMPS < <(ls -1t "${CANON_DIR}"/*.dump 2>/dev/null || true)
TOTAL="${#DUMPS[@]}"
NOW_EPOCH="$(date +%s)"
PRUNED=0

for (( i=0; i<TOTAL; i++ )); do
  dump="${DUMPS[$i]}"
  if [[ -L "$dump" ]] || [[ "$(dirname "$dump")" != "$CANON_DIR" ]]; then
    continue
  fi
  if (( i < KEEP_MIN )); then
    continue
  fi
  mtime="$(stat -c %Y "$dump" 2>/dev/null || stat -f %m "$dump")"
  age_days=$(( (NOW_EPOCH - mtime) / 86400 ))
  if (( age_days >= MAX_AGE_DAYS )); then
    base="${dump%.dump}"
    if [[ "$DRY_RUN" == "true" ]]; then
      echo "[DRY-RUN] Would prune: ${base}.{dump,sha256,manifest.json} (age=${age_days}d)"
    else
      for ext in .dump .sha256 .manifest.json; do
        target="${base}${ext}"
        if [[ -f "$target" && ! -L "$target" && "$(dirname "$target")" == "$CANON_DIR" ]]; then
          rm -f "$target"
        fi
      done
      echo "[PRUNED] ${base}.{dump,sha256,manifest.json} (age=${age_days}d)"
    fi
    PRUNED=$((PRUNED + 1))
  fi
done

echo "[OK] Retention check complete: total=${TOTAL} keep_min=${KEEP_MIN} pruned=${PRUNED} dry_run=${DRY_RUN}"
