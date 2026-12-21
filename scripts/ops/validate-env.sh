#!/usr/bin/env bash
# ==============================================================================
# OrynX Environment Configuration Validator (Step 37 — Hardened)
# ==============================================================================
set -euo pipefail

ENV_FILE=".env"
FILE_EXPLICITLY_SET="false"
TEMPLATE_MODE="false"
OBSERVABILITY_PROFILE="false"
PRODUCTION_MODE="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --file)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "[ERROR] --file requires a path" >&2
        echo "[FIX] Pass the staging file with --file <path>." >&2
        exit 2
      fi
      ENV_FILE="$2"
      FILE_EXPLICITLY_SET="true"
      shift 2
      ;;
    --template) TEMPLATE_MODE="true"; shift ;;
    --production) PRODUCTION_MODE="true"; shift ;;
    --profile)
      if [[ $# -lt 2 ]]; then
        echo "[ERROR] --profile requires a profile name" >&2
        echo "[FIX] Pass --profile observability only when that Compose profile is enabled." >&2
        exit 2
      fi
      if [[ "$2" == "observability" ]]; then
        OBSERVABILITY_PROFILE="true"
      else
        echo "[ERROR] Unsupported profile: $2" >&2
        echo "[FIX] Use --profile observability only when that Compose profile is enabled." >&2
        exit 2
      fi
      shift 2
      ;;
    *)
      echo "[ERROR] Unknown argument: $1" >&2
      echo "[FIX] Use --file <path>, --template, --production, or --profile observability." >&2
      exit 2
      ;;
  esac
done

if [[ "$PRODUCTION_MODE" == "true" && "$FILE_EXPLICITLY_SET" != "true" ]]; then
  echo "[ERROR] Production validation requires an explicitly supplied environment file." >&2
  echo "[FIX] Pass the staging configuration with --file <path>." >&2
  exit 2
fi

if [[ ! -f "$ENV_FILE" ]]; then
  echo "[ERROR] Environment file not found: $ENV_FILE" >&2
  echo "[FIX] Pass an existing file with --file <path>." >&2
  exit 1
fi

ERRORS=0
WARNINGS=0

fail() {
  echo "[FAIL] $1"
  echo "[FIX] Correct the named setting in the supplied file; see .env.staging.example and docs/runbooks/STAGING_DEPLOYMENT_CHECKLIST.md."
  ERRORS=$((ERRORS + 1))
}
warn() { echo "[WARN] $1"; WARNINGS=$((WARNINGS + 1)); }
pass() { echo "[PASS] $1"; }
utf8_byte_length() { LC_ALL=C printf '%s' "$1" | wc -c | tr -d '[:space:]'; }

validate_pkcs8_rsa_private_key() {
  local private_pem="$1" private_path="$2" key_bits normalized_pem
  command -v openssl >/dev/null 2>&1 || return 1
  if [[ -n "$private_path" ]]; then
    grep -Fq -- '-----BEGIN PRIVATE KEY-----' "$private_path" 2>/dev/null &&
      grep -Fq -- '-----END PRIVATE KEY-----' "$private_path" 2>/dev/null || return 1
    openssl pkey -in "$private_path" -check -noout >/dev/null 2>&1 || return 1
    key_bits="$(openssl pkey -in "$private_path" -pubout 2>/dev/null |
      openssl pkey -pubin -text -noout 2>/dev/null |
      awk -F '[()]' '/Public-Key:/ { gsub(/ bit/, "", $2); print $2 }')"
    [[ "$key_bits" =~ ^[0-9]+$ ]] && (( key_bits >= 2048 ))
    return $?
  fi
  [[ "$private_pem" == *"-----BEGIN PRIVATE KEY-----"* &&
     "$private_pem" == *"-----END PRIVATE KEY-----"* ]] || return 1
  normalized_pem="${private_pem//\\n/$'\n'}"
  openssl pkey -in <(printf '%s' "$normalized_pem") -check -noout >/dev/null 2>&1 || return 1
  key_bits="$(openssl pkey -in <(printf '%s' "$normalized_pem") -pubout 2>/dev/null |
    openssl pkey -pubin -text -noout 2>/dev/null |
    awk -F '[()]' '/Public-Key:/ { gsub(/ bit/, "", $2); print $2 }')"
  [[ "$key_bits" =~ ^[0-9]+$ ]] && (( key_bits >= 2048 ))
}

valid_https_url() {
  local value="$1" expected_path="$2" host port path
  [[ "$value" =~ ^https://([A-Za-z0-9.-]+)(:([0-9]{1,5}))?(/[^?#]*)?$ ]] || return 1
  host="${BASH_REMATCH[1],,}"
  port="${BASH_REMATCH[3]:-}"
  path="${BASH_REMATCH[4]:-/}"
  [[ "$host" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] || return 1
  [[ "$host" != *.localhost && ! "$host" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]] || return 1
  if [[ -n "$port" ]] && (( 10#$port < 1 || 10#$port > 65535 )); then return 1; fi
  if [[ "$expected_path" == "<origin>" && "$path" != "/" ]]; then return 1; fi
  [[ "$expected_path" == "<origin>" || "$path" == "$expected_path" ]]
}

validate_https_origin_list() {
  local key="$1" value="${VARS[$1]:-}" origin valid=true
  local -a origins
  if [[ -z "$value" ]]; then
    fail "$key must contain explicit HTTPS origins with public DNS hosts"
    return
  fi
  IFS=',' read -r -a origins <<< "$value"
  for origin in "${origins[@]}"; do
    origin="${origin#"${origin%%[![:space:]]*}"}"
    origin="${origin%"${origin##*[![:space:]]}"}"
    if [[ -z "$origin" ]] || ! valid_https_url "$origin" "<origin>"; then
      valid=false
      break
    fi
  done
  if [[ "$valid" == "true" ]]; then
    pass "$key contains explicit HTTPS origins"
  else
    fail "$key must contain only explicit HTTPS origins with public DNS hosts"
  fi
}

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

if [[ "$PRODUCTION_MODE" == "true" ]]; then
  for k in "${!VARS[@]}"; do
    if [[ "${VARS[$k]}" == replace_with_* ]]; then
      fail "Placeholder value still set for $k"
    fi
  done
fi

REQUIRED_KEYS=(
  POSTGRES_DB
  POSTGRES_USER
  POSTGRES_PASSWORD
  SPRING_DATASOURCE_USERNAME
  SPRING_DATASOURCE_PASSWORD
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
legacy_auth="${VARS[ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED]:-false}"
legacy_verify="${VARS[ORYNX_JWT_LEGACY_HS256_ENABLED]:-false}"
if [[ "${legacy_auth,,}" == "true" || "${legacy_verify,,}" == "true" ]]; then
  warn "Legacy HS256 migration mode is enabled — ensure a sunset plan is active"
  jwt_len="$(utf8_byte_length "$jwt_val")"
  if (( jwt_len < 32 )); then
    fail "JWT_SECRET must be at least 32 UTF-8 bytes when legacy HS256 is enabled (current length: $jwt_len bytes)"
  else
    pass "JWT_SECRET satisfies >= 32-byte minimum length"
  fi
elif [[ -n "$jwt_val" ]]; then
  jwt_len="$(utf8_byte_length "$jwt_val")"
  if (( jwt_len < 32 )); then
    fail "JWT_SECRET must be at least 32 UTF-8 bytes if provided (current length: $jwt_len bytes)"
  else
    pass "Optional JWT_SECRET satisfies >= 32-byte minimum length"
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
if [[ "$PRODUCTION_MODE" != "true" && "${boot_enabled,,}" == "true" ]]; then
  warn "ORYNX_AUTH_BOOTSTRAP_ENABLED=true — disable after initial ADMIN provisioning"
  boot_email="${VARS[ORYNX_AUTH_BOOTSTRAP_EMAIL]:-}"
  boot_pass="${VARS[ORYNX_AUTH_BOOTSTRAP_PASSWORD]:-}"
  if [[ -z "$boot_email" || "$boot_email" != *@*.* ]]; then
    fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires a valid ORYNX_AUTH_BOOTSTRAP_EMAIL"
  fi
  if [[ -z "$boot_pass" || "${#boot_pass}" -lt 12 ]]; then
    fail "ORYNX_AUTH_BOOTSTRAP_ENABLED=true requires ORYNX_AUTH_BOOTSTRAP_PASSWORD >= 12 characters"
  fi
elif [[ "$PRODUCTION_MODE" != "true" ]]; then
  pass "ORYNX_AUTH_BOOTSTRAP_ENABLED is safely disabled"
fi

if [[ "$PRODUCTION_MODE" == "true" ]]; then
  active_key_id="${VARS[ORYNX_AUTH_JWT_ACTIVE_KEY_ID]:-}"
  if [[ -z "$active_key_id" || "$active_key_id" == replace_with_* ]]; then
    fail "Production requires a stable ORYNX_AUTH_JWT_ACTIVE_KEY_ID"
  else
    pass "Persistent JWT key ID is configured"
  fi

  ephemeral="${VARS[ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED]:-false}"
  if [[ "${ephemeral,,}" != "false" ]]; then
    fail "Production requires ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false"
  else
    pass "Ephemeral JWT signing is disabled"
  fi
  private_pem="${VARS[ORYNX_AUTH_JWT_PRIVATE_KEY_PEM]:-}"
  private_path="${VARS[ORYNX_AUTH_JWT_PRIVATE_KEY_PATH]:-}"
  if [[ -n "$private_pem" || -n "$private_path" ]]; then
    if ! command -v openssl >/dev/null 2>&1; then
      fail "OpenSSL is required to validate production RS256 signing key material"
    elif validate_pkcs8_rsa_private_key "$private_pem" "$private_path"; then
      pass "Persistent PKCS#8 RSA signing key (>= 2048 bits) is valid"
    elif [[ -n "$private_path" ]]; then
      fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PATH must identify a readable, valid PKCS#8 RSA key of at least 2048 bits"
    else
      fail "ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must contain a valid PKCS#8 RSA key of at least 2048 bits"
    fi
  else
    fail "Production requires ORYNX_AUTH_JWT_PRIVATE_KEY_PEM or ORYNX_AUTH_JWT_PRIVATE_KEY_PATH"
  fi

  service_auth="${VARS[ORYNX_INTERNAL_SERVICE_AUTH_TOKEN]:-}"
  if [[ -z "$service_auth" || "$service_auth" == replace_with_* ]]; then
    fail "Production requires ORYNX_INTERNAL_SERVICE_AUTH_TOKEN with at least 32 bytes"
  elif [[ $(utf8_byte_length "$service_auth") -lt 32 ]]; then
    fail "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must be at least 32 bytes"
  else
    pass "ORYNX_INTERNAL_SERVICE_AUTH_TOKEN satisfies >= 32-byte minimum length"
  fi

  for k in ORYNX_CONNECTORS_OAUTH_STATE_SECRET; do
    val="${VARS[$k]:-}"
    if [[ -z "$val" || "$val" == replace_with_* ]]; then
      fail "Production requires $k"
    else
      if [[ $(utf8_byte_length "$val") -lt 32 ]]; then
        fail "$k must contain at least 32 bytes"
      else
        pass "$k is configured with sufficient length"
      fi
    fi
  done

  master_key="${VARS[ORYNX_SECRETS_MASTER_KEY]:-}"
  if [[ -z "$master_key" || "$master_key" == replace_with_* ]]; then
    fail "Production requires ORYNX_SECRETS_MASTER_KEY"
  else
    decoded_length="$(printf '%s' "$master_key" | base64 -d 2>/dev/null | wc -c | tr -d '[:space:]' || true)"
    if [[ $(utf8_byte_length "$master_key") -eq 32 || "$decoded_length" == "32" ]]; then
      pass "ORYNX_SECRETS_MASTER_KEY has valid 256-bit key material"
    else
      fail "ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes"
    fi
  fi

  jwks_uri="${VARS[ORYNX_JWT_JWKS_URI]:-}"
  if [[ -n "$jwks_uri" && ! "$jwks_uri" =~ ^https?://[^@/[:space:]]+ ]]; then
    fail "ORYNX_JWT_JWKS_URI must be an http(s) URL without embedded credentials"
  fi

  if [[ "${VARS[ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED]:-false,,}" == "true" || "${VARS[ORYNX_JWT_LEGACY_HS256_ENABLED]:-false,,}" == "true" ]]; then
    fail "Legacy HS256 JWT mode is forbidden in production"
  fi

  validate_https_origin_list ORYNX_CORS_ALLOWED_ORIGINS
  validate_https_origin_list WEBSOCKET_ALLOWED_ORIGINS

  for k in NEXT_PUBLIC_API_BASE_URL NEXT_PUBLIC_WS_BASE_URL; do
    val="${VARS[$k]:-}"
    if valid_https_url "$val" "<origin>"; then
      pass "$k is configured with HTTPS"
    else
      fail "$k must be an explicit HTTPS URL with a public DNS host"
    fi
  done

  callback="${VARS[ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI]:-}"
  if valid_https_url "$callback" "/api/v1/connectors/oauth/google/callback"; then
    pass "Production Google OAuth callback is configured"
  else
    fail "Production Google OAuth callback must be HTTPS and use the supported callback path"
  fi

  frontend_redirect="${VARS[ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL]:-}"
  if valid_https_url "$frontend_redirect" "/integrations"; then
    pass "Production OAuth frontend redirect is configured"
  else
    fail "Production OAuth frontend redirect must be HTTPS and use /integrations"
  fi

  for k in GOOGLE_OAUTH_CLIENT_ID GOOGLE_OAUTH_CLIENT_SECRET; do
    val="${VARS[$k]:-}"
    if [[ -z "$val" || "$val" == replace_with_* ]]; then
      fail "Production requires $k"
    fi
  done

  if [[ "${VARS[ORYNX_SECURITY_HSTS_ENABLED]:-false,,}" != "true" ]]; then
    fail "Production requires ORYNX_SECURITY_HSTS_ENABLED=true"
  else
    pass "Production HSTS is enabled"
  fi

  if [[ -z "${VARS[ORYNX_AUTH_BOOTSTRAP_ENABLED]:-}" || "${boot_enabled,,}" != "false" ]]; then
    fail "Production requires ORYNX_AUTH_BOOTSTRAP_ENABLED=false"
  else
    pass "Admin bootstrap is disabled"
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
