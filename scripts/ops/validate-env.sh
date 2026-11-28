#!/usr/bin/env bash
# ==============================================================================
# OrynX Environment Configuration Validator (Step 37)
# ==============================================================================
# Validates an environment file (.env or .env.example) without ever printing
# secret values or modifying the file.
#
# Usage:
#   bash scripts/ops/validate-env.sh [--file .env] [--template] [--profile observability]
# ==============================================================================
set -euo pipefail

ENV_FILE=".env"
TEMPLATE_MODE="false"
OBSERVABILITY_PROFILE="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --file) ENV_FILE="$2"; shift 2 ;;
    --template) TEMPLATE_MODE="true"; shift ;;
    --profile)
      if [[ "$2" == "observability" ]]; then OBSERVABILITY_PROFILE="true"; fi
      shift 2
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ ! -f "$ENV_FILE" ]]; then
  echo "[ERROR] Environment file not found: $ENV_FILE" >&2
  exit 1
fi

declare -A VARS=()
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]] && continue
  if [[ "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
    key="${BASH_REMATCH[1]}"
    val="${BASH_REMATCH[2]}"
    VARS["$key"]="$val"
  fi
done < "$ENV_FILE"

ERRORS=0
WARNINGS=0

fail() { echo "[FAIL] $1"; ERRORS=$((ERRORS + 1)); }
warn() { echo "[WARN] $1"; WARNINGS=$((WARNINGS + 1)); }
pass() { echo "[PASS] $1"; }

REQUIRED_KEYS=(
  POSTGRES_DB
  POSTGRES_USER
  POSTGRES_PASSWORD
  SPRING_DATASOURCE_USERNAME
  SPRING_DATASOURCE_PASSWORD
  JWT_SECRET
  NVIDIA_API_KEY
)

for k in "${REQUIRED_KEYS[@]}"; do
  val="${VARS[$k]:-}"
  if [[ -z "$val" ]]; then
    fail "Missing required variable: $k"
  elif [[ "$TEMPLATE_MODE" == "false" && "$val" == replace_with_* ]]; then
    fail "Placeholder value still set for $k (must be replaced before runtime)"
  else
    pass "Required variable present: $k"
  fi
done

# JWT_SECRET length check (>= 32 bytes for HS256)
jwt_val="${VARS[JWT_SECRET]:-}"
if [[ -n "$jwt_val" ]]; then
  jwt_len="${#jwt_val}"
  if (( jwt_len < 32 )); then
    fail "JWT_SECRET must be at least 32 characters (256 bits) for HS256 (current length: $jwt_len)"
  else
    pass "JWT_SECRET satisfies >= 32 character minimum length"
  fi
fi

# Database password consistency check (without printing values)
if [[ -n "${VARS[POSTGRES_PASSWORD]:-}" && -n "${VARS[SPRING_DATASOURCE_PASSWORD]:-}" ]]; then
  if [[ "${VARS[POSTGRES_PASSWORD]}" != "${VARS[SPRING_DATASOURCE_PASSWORD]}" ]]; then
    warn "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD differ (verify intentional separate DB roles)"
  else
    pass "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD are consistent"
  fi
fi

# ADMIN bootstrap safety check
boot_enabled="${VARS[ORYNX_AUTH_BOOTSTRAP_ENABLED]:-false}"
if [[ "${boot_enabled,,}" == "true" ]]; then
  warn "ORYNX_AUTH_BOOTSTRAP_ENABLED=true — disable after initial ADMIN provisioning"
  boot_email="${VARS[ORYNX_AUTH_BOOTSTRAP_EMAIL]:-}"
  boot_pass="${VARS[ORYNX_AUTH_BOOTSTRAP_PASSWORD]:-}"
  if [[ -z "$boot_email" || "$boot_email" != *@*.* ]]; then
    fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires a valid ORYNX_AUTH_BOOTSTRAP_EMAIL"
  fi
  if [[ -z "$boot_pass" || "${#boot_pass}" -lt 12 ]]; then
    fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires ORYNX_AUTH_BOOTSTRAP_PASSWORD >= 12 characters"
  fi
else
  pass "ORYNX_AUTH_BOOTSTRAP_ENABLED is safely disabled"
fi

# Optional observability profile variables
if [[ "$OBSERVABILITY_PROFILE" == "true" ]]; then
  for k in GRAFANA_ADMIN_PASSWORD POSTGRES_MONITOR_PASSWORD; do
    val="${VARS[$k]:-}"
    if [[ -z "$val" ]]; then
      fail "Observability profile requires $k"
    elif [[ "$TEMPLATE_MODE" == "false" && "$val" == replace_with_* ]]; then
      fail "Placeholder value still set for observability variable $k"
    else
      pass "Observability variable present: $k"
    fi
  done
fi

echo "=== Validation Summary ($ENV_FILE): errors=$ERRORS warnings=$WARNINGS ==="
if (( ERRORS > 0 )); then
  exit 1
fi
