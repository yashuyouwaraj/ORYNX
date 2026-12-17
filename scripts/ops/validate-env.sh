#!/usr/bin/env bash
# ==============================================================================
# OrynX Environment Configuration Validator (Step 37 — Hardened)
# ==============================================================================
set -euo pipefail

ENV_FILE=".env"
TEMPLATE_MODE="false"
OBSERVABILITY_PROFILE="false"
PRODUCTION_MODE="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --file) ENV_FILE="$2"; shift 2 ;;
    --template) TEMPLATE_MODE="true"; shift ;;
    --production) PRODUCTION_MODE="true"; shift ;;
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

ERRORS=0
WARNINGS=0

fail() { echo "[FAIL] $1"; ERRORS=$((ERRORS + 1)); }
warn() { echo "[WARN] $1"; WARNINGS=$((WARNINGS + 1)); }
pass() { echo "[PASS] $1"; }

strip_quotes() {
  local s="$1"
  if (( ${#s} >= 2 )); then
    if [[ ( "${s:0:1}" == '"' && "${s: -1}" == '"' ) || ( "${s:0:1}" == "'" && "${s: -1}" == "'" ) ]]; then
      printf '%s' "${s:1:${#s}-2}"
      return
    fi
  fi
  printf '%s' "$s"
}

declare -A VARS=()
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]] && continue
  if [[ "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
    key="${BASH_REMATCH[1]}"
    val="$(strip_quotes "${BASH_REMATCH[2]}")"
    if [[ -v VARS["$key"] ]]; then
      warn "Duplicate key detected in ${ENV_FILE}: ${key} (last value wins)"
    fi
    VARS["$key"]="$val"
  fi
done < "$ENV_FILE"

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

jwt_val="${VARS[JWT_SECRET]:-}"
if [[ -n "$jwt_val" ]]; then
  jwt_len="${#jwt_val}"
  if (( jwt_len < 32 )); then
    fail "JWT_SECRET must be at least 32 characters (256 bits) for HS256 (current length: $jwt_len)"
  else
    pass "JWT_SECRET satisfies >= 32 character minimum length"
  fi
fi

if [[ -n "${VARS[POSTGRES_PASSWORD]:-}" && -n "${VARS[SPRING_DATASOURCE_PASSWORD]:-}" ]]; then
  if [[ "${VARS[POSTGRES_PASSWORD]}" != "${VARS[SPRING_DATASOURCE_PASSWORD]}" ]]; then
    warn "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD differ (verify intentional separate DB roles)"
  else
    pass "POSTGRES_PASSWORD and SPRING_DATASOURCE_PASSWORD are consistent"
  fi
fi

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

if [[ "$PRODUCTION_MODE" == "true" ]]; then
  ephemeral="${VARS[ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED]:-false}"
  if [[ "${ephemeral,,}" == "true" ]]; then
    fail "ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true is forbidden in production"
  fi
  if [[ -z "${VARS[ORYNX_AUTH_JWT_PRIVATE_KEY_PEM]:-}" && -z "${VARS[ORYNX_AUTH_JWT_PRIVATE_KEY_PATH]:-}" ]]; then
    fail "Production requires ORYNX_AUTH_JWT_PRIVATE_KEY_PEM or ORYNX_AUTH_JWT_PRIVATE_KEY_PATH"
  fi
  for k in ORYNX_SECRETS_MASTER_KEY ORYNX_CONNECTORS_OAUTH_STATE_SECRET; do
    val="${VARS[$k]:-}"
    if [[ -z "$val" || "$val" == replace_with_* ]]; then
      fail "Production requires $k"
    else
      pass "Production variable configured: $k"
    fi
  done
  if [[ "${VARS[ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED]:-false,,}" == "true" || "${VARS[ORYNX_JWT_LEGACY_HS256_ENABLED]:-false,,}" == "true" ]]; then
    fail "Legacy HS256 JWT mode is forbidden in production"
  fi
  cors="${VARS[ORYNX_CORS_ALLOWED_ORIGINS]:-http://localhost:3000,http://127.0.0.1:3000}"
  if [[ "$cors" == "*" || "$cors" =~ (^|,)localhost(:|/|$|,) || "$cors" =~ (^|,)127\.0\.0\.1(:|/|$|,) ]]; then
    fail "Production CORS origins must be explicit and cannot use loopback or '*'"
  fi
  callback="${VARS[ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI]:-}"
  if [[ -z "$callback" || "$callback" == replace_with_* || ! "$callback" =~ ^https://[^@/\ ]+/ ]]; then
    fail "Production Google OAuth callback must use an approved HTTPS URL"
  fi
  if [[ "${boot_enabled,,}" == "true" ]]; then
    fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true is forbidden in production"
  fi
fi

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
