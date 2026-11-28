#!/usr/bin/env bash
# ==============================================================================
# OrynX PostgreSQL Backup Integrity Verifier (Step 37 — Hardened)
# ==============================================================================
set -euo pipefail

DUMP_FILE=""
CONTAINER=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dump) DUMP_FILE="$2"; shift 2 ;;
    --container) CONTAINER="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$DUMP_FILE" || ! -f "$DUMP_FILE" ]]; then
  echo "[ERROR] --dump <path-to-.dump> is required and must exist" >&2
  exit 1
fi

if [[ -n "$CONTAINER" && ! "$CONTAINER" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$ ]]; then
  echo "[ERROR] Invalid container identifier" >&2
  exit 1
fi

BASE="${DUMP_FILE%.dump}"
SHA_FILE="${BASE}.sha256"
MANIFEST_FILE="${BASE}.manifest.json"

[[ -f "$SHA_FILE" ]] || { echo "[FAIL] Missing checksum file: $SHA_FILE" >&2; exit 1; }
[[ -f "$MANIFEST_FILE" ]] || { echo "[FAIL] Missing manifest file: $MANIFEST_FILE" >&2; exit 1; }

EXPECTED_SHA="$(awk '{print $1}' "$SHA_FILE")"
ACTUAL_SHA="$(sha256sum "$DUMP_FILE" | awk '{print $1}')"
if [[ "$EXPECTED_SHA" != "$ACTUAL_SHA" ]]; then
  echo "[FAIL] SHA-256 mismatch! expected=$EXPECTED_SHA actual=$ACTUAL_SHA" >&2
  exit 1
fi

MANIFEST_SHA="$(sed -n 's/.*"sha256"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$MANIFEST_FILE" | head -n 1)"
MANIFEST_SIZE="$(sed -n 's/.*"sizeBytes"[[:space:]]*:[[:space:]]*\([0-9]*\).*/\1/p' "$MANIFEST_FILE" | head -n 1)"
ACTUAL_SIZE="$(wc -c < "$DUMP_FILE" | tr -d ' ')"

if [[ "$MANIFEST_SHA" != "$ACTUAL_SHA" ]]; then
  echo "[FAIL] Manifest sha256 mismatch! manifest=$MANIFEST_SHA actual=$ACTUAL_SHA" >&2
  exit 1
fi
if [[ "$MANIFEST_SIZE" != "$ACTUAL_SIZE" ]]; then
  echo "[FAIL] Manifest sizeBytes mismatch! manifest=$MANIFEST_SIZE actual=$ACTUAL_SIZE" >&2
  exit 1
fi
echo "[PASS] SHA-256 checksum and manifest consistency verified"

if [[ -n "$CONTAINER" ]]; then
  TOC_COUNT="$(docker exec -i "$CONTAINER" pg_restore --list < "$DUMP_FILE" | grep -vc '^;' || true)"
else
  TOC_COUNT="$(docker run --rm -i postgres:17 pg_restore --list < "$DUMP_FILE" | grep -vc '^;' || true)"
fi

if (( TOC_COUNT <= 0 )); then
  echo "[FAIL] pg_restore --list found no archive entries" >&2
  exit 1
fi

echo "[PASS] pg_restore TOC verified (${TOC_COUNT} archive entries)"
