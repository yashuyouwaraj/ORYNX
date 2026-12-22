#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
VALIDATOR="${ROOT}/scripts/ops/validate-env.sh"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

KEY_FILE="${TMP_DIR}/jwt-private-key.pem"
WEAK_KEY_FILE="${TMP_DIR}/weak-jwt-private-key.pem"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$KEY_FILE" >/dev/null 2>&1
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:1024 -out "$WEAK_KEY_FILE" >/dev/null 2>&1
KEY_INLINE="$(awk '{printf "%s\\n", $0}' "$KEY_FILE")"
BASE="${TMP_DIR}/production.env"
OUTPUT="${TMP_DIR}/validator.out"

cat >"$BASE" <<ENV
POSTGRES_DB=orynx
POSTGRES_USER=orynx
POSTGRES_PASSWORD=fixture-database-password
SPRING_DATASOURCE_USERNAME=orynx
SPRING_DATASOURCE_PASSWORD=fixture-database-password
NVIDIA_API_KEY=fixture-nvidia-key
ORYNX_AUTH_JWT_PRIVATE_KEY_PEM="$KEY_INLINE"
ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false
ORYNX_AUTH_JWT_ACTIVE_KEY_ID=fixture-key-1
ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED=false
ORYNX_JWT_LEGACY_HS256_ENABLED=false
ORYNX_INTERNAL_SERVICE_AUTH_TOKEN=01234567890123456789012345678901
ORYNX_SECRETS_MASTER_KEY=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=abcdefghijklmnopqrstuvwxyz123456
ORYNX_CORS_ALLOWED_ORIGINS=https://app.example.test
WEBSOCKET_ALLOWED_ORIGINS=https://app.example.test
NEXT_PUBLIC_API_BASE_URL=https://api.example.test
NEXT_PUBLIC_WS_BASE_URL=https://api.example.test
ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI=https://api.example.test/api/v1/connectors/oauth/google/callback
ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL=https://app.example.test/integrations
GOOGLE_OAUTH_CLIENT_ID=fixture-google-client
GOOGLE_OAUTH_CLIENT_SECRET=fixture-google-secret
ORYNX_SECURITY_HSTS_ENABLED=true
ORYNX_AUTH_BOOTSTRAP_ENABLED=false
ENV

set_value() {
  local file="$1" key="$2" value="$3"
  local next="${file}.next"
  if grep -q "^${key}=" "$file"; then
    awk -v key="$key" -v value="$value" 'index($0, key "=") == 1 { print key "=" value; next } { print }' "$file" >"$next"
  else
    cat "$file" >"$next"
    printf '%s=%s\n' "$key" "$value" >>"$next"
  fi
  mv "$next" "$file"
}

remove_key() {
  local file="$1" key="$2"
  local next="${file}.next"
  grep -v "^${key}=" "$file" >"$next" || true
  mv "$next" "$file"
}

assert_pass() {
  local label="$1" file="$2"
  local before after
  before="$(sha256sum "$file" | awk '{print $1}')"
  if ! bash "$VALIDATOR" --file "$file" --production >"$OUTPUT" 2>&1 ||
    ! grep -Fq 'errors=0 warnings=0' "$OUTPUT"; then
    printf '[FAIL] %s\n' "$label"
    cat "$OUTPUT"
    exit 1
  fi
  after="$(sha256sum "$file" | awk '{print $1}')"
  if [[ "$before" != "$after" ]]; then
    printf '[FAIL] %s modified the input file\n' "$label"
    exit 1
  fi
  if grep -Fq -- 'fixture-google-secret' "$OUTPUT" ||
    grep -Fq -- '-----BEGIN PRIVATE KEY-----' "$OUTPUT" ||
    grep -Fq -- 'replace_with_' "$OUTPUT"; then
    echo '[FAIL] validator exposed a secret value'
    exit 1
  fi
  printf '[PASS] %s\n' "$label"
}

assert_fail_contains() {
  local label="$1" file="$2" expected="$3"
  local before after
  before="$(sha256sum "$file" | awk '{print $1}')"
  if bash "$VALIDATOR" --file "$file" --production >"$OUTPUT" 2>&1; then
    printf '[FAIL] %s unexpectedly passed\n' "$label"
    cat "$OUTPUT"
    exit 1
  fi
  if ! grep -Fq "$expected" "$OUTPUT"; then
    printf '[FAIL] %s did not report expected validation failure\n' "$label"
    cat "$OUTPUT"
    exit 1
  fi
  if ! grep -Fq '[FIX]' "$OUTPUT"; then
    printf '[FAIL] %s did not provide remediation instructions\n' "$label"
    cat "$OUTPUT"
    exit 1
  fi
  after="$(sha256sum "$file" | awk '{print $1}')"
  if [[ "$before" != "$after" ]]; then
    printf '[FAIL] %s modified the input file\n' "$label"
    exit 1
  fi
  if grep -Fq -- 'fixture-google-secret' "$OUTPUT" ||
    grep -Fq -- '-----BEGIN PRIVATE KEY-----' "$OUTPUT" ||
    grep -Fq -- 'replace_with_' "$OUTPUT"; then
    echo '[FAIL] validator exposed a secret value'
    exit 1
  fi
  printf '[PASS] %s\n' "$label"
}

if bash "$VALIDATOR" --production >"$OUTPUT" 2>&1; then
  echo '[FAIL] production validation did not require an explicit file'
  exit 1
fi
if ! grep -Fq 'Production validation requires an explicitly supplied environment file' "$OUTPUT" ||
  ! grep -Fq '[FIX] Pass the staging configuration with --file <path>.' "$OUTPUT"; then
  echo '[FAIL] missing --file did not provide safe remediation'
  cat "$OUTPUT"
  exit 1
fi
printf '[PASS] production validation requires an explicit environment file\n'

assert_pass 'valid production configuration' "$BASE"

CASE="${TMP_DIR}/missing-key-id.env"
cp "$BASE" "$CASE"
remove_key "$CASE" ORYNX_AUTH_JWT_ACTIVE_KEY_ID
assert_fail_contains 'rejects missing persistent JWT key ID' "$CASE" 'Production requires a stable ORYNX_AUTH_JWT_ACTIVE_KEY_ID'

CASE="${TMP_DIR}/weak-private-key.env"
cp "$BASE" "$CASE"
remove_key "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PEM
set_value "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PATH "$WEAK_KEY_FILE"
assert_fail_contains 'rejects RSA keys weaker than 2048 bits' "$CASE" 'ORYNX_AUTH_JWT_PRIVATE_KEY_PATH must identify a readable, valid PKCS#8 RSA key of at least 2048 bits'

CASE="${TMP_DIR}/private-key-path.env"
cp "$BASE" "$CASE"
remove_key "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PEM
set_value "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PATH "$KEY_FILE"
assert_pass 'valid PKCS#8 private key file' "$CASE"

CASE="${TMP_DIR}/missing-private-key.env"
cp "$BASE" "$CASE"
remove_key "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PEM
set_value "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PATH "${TMP_DIR}/missing-private-key.pem"
assert_fail_contains 'rejects unreadable PKCS#8 private key path' "$CASE" 'ORYNX_AUTH_JWT_PRIVATE_KEY_PATH must identify a readable, valid PKCS#8 RSA key'

CASE="${TMP_DIR}/invalid-private-key.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_AUTH_JWT_PRIVATE_KEY_PEM '-----BEGIN PRIVATE KEY-----\nnot-a-private-key\n-----END PRIVATE KEY-----'
assert_fail_contains 'rejects malformed PKCS#8 private key' "$CASE" 'ORYNX_AUTH_JWT_PRIVATE_KEY_PEM must contain a valid PKCS#8 RSA key'

CASE="${TMP_DIR}/ephemeral.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED true
assert_fail_contains 'rejects ephemeral JWT even with a persistent key' "$CASE" 'Production requires ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false'

CASE="${TMP_DIR}/strict-fields.env"
cp "$BASE" "$CASE"
remove_key "$CASE" ORYNX_INTERNAL_SERVICE_AUTH_TOKEN
set_value "$CASE" ORYNX_CORS_ALLOWED_ORIGINS 'https://app.example.test/path'
set_value "$CASE" NEXT_PUBLIC_API_BASE_URL 'http://api.example.test'
set_value "$CASE" NEXT_PUBLIC_WS_BASE_URL 'http://api.example.test'
set_value "$CASE" ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI 'http://api.example.test/api/v1/connectors/oauth/google/callback'
set_value "$CASE" ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL 'http://app.example.test/integrations'
set_value "$CASE" ORYNX_SECURITY_HSTS_ENABLED false
set_value "$CASE" ORYNX_AUTH_BOOTSTRAP_ENABLED true
assert_fail_contains 'checks production fields even when internal auth is missing' "$CASE" 'Production requires ORYNX_INTERNAL_SERVICE_AUTH_TOKEN'
for expected in \
  'ORYNX_CORS_ALLOWED_ORIGINS must contain only explicit HTTPS origins' \
  'NEXT_PUBLIC_API_BASE_URL must be an explicit HTTPS URL' \
  'NEXT_PUBLIC_WS_BASE_URL must be an explicit HTTPS URL' \
  'Production Google OAuth callback must be HTTPS' \
  'Production OAuth frontend redirect must be HTTPS' \
  'Production requires ORYNX_SECURITY_HSTS_ENABLED=true' \
  'Production requires ORYNX_AUTH_BOOTSTRAP_ENABLED=false'; do
  if ! grep -Fq "$expected" "$OUTPUT"; then
    printf '[FAIL] strict production case missing expected failure: %s\n' "$expected"
    cat "$OUTPUT"
    exit 1
  fi
done

CASE="${TMP_DIR}/incorrect-oauth-paths.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI 'https://api.example.test/wrong-callback'
set_value "$CASE" ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL 'https://app.example.test/wrong-page'
assert_fail_contains 'rejects incorrect HTTPS OAuth paths' "$CASE" 'Production Google OAuth callback must be HTTPS and use the supported callback path'
if ! grep -Fq 'Production OAuth frontend redirect must be HTTPS and use /integrations' "$OUTPUT"; then
  echo '[FAIL] incorrect frontend OAuth redirect path was not rejected'
  cat "$OUTPUT"
  exit 1
fi

CASE="${TMP_DIR}/missing-required.env"
cp "$BASE" "$CASE"
remove_key "$CASE" NVIDIA_API_KEY
assert_fail_contains 'rejects missing required provider setting' "$CASE" 'Missing required variable: NVIDIA_API_KEY'

CASE="${TMP_DIR}/master-key.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_SECRETS_MASTER_KEY too-short
assert_fail_contains 'rejects invalid AES-256 master key length' "$CASE" 'ORYNX_SECRETS_MASTER_KEY must decode to exactly 32 bytes'

CASE="${TMP_DIR}/master-key-placeholder.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_SECRETS_MASTER_KEY replace_with_base64_32_byte_key
assert_fail_contains 'rejects placeholder encryption key material' "$CASE" 'Production requires ORYNX_SECRETS_MASTER_KEY'

CASE="${TMP_DIR}/optional-placeholder.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_JWT_JWKS_URI replace_with_internal_jwks_url
assert_fail_contains 'rejects placeholders in optional production settings' "$CASE" 'Placeholder value still set for ORYNX_JWT_JWKS_URI'

CASE="${TMP_DIR}/legacy-hs256-without-secret.env"
cp "$BASE" "$CASE"
set_value "$CASE" ORYNX_JWT_LEGACY_HS256_ENABLED true
remove_key "$CASE" JWT_SECRET
assert_fail_contains 'requires a strong key when legacy HS256 is enabled' "$CASE" 'JWT_SECRET must be at least 32 UTF-8 bytes when legacy HS256 is enabled'

DEV="${TMP_DIR}/development.env"
cat >"$DEV" <<'ENV'
POSTGRES_DB=orynx
POSTGRES_USER=orynx
POSTGRES_PASSWORD=fixture-database-password
SPRING_DATASOURCE_USERNAME=orynx
SPRING_DATASOURCE_PASSWORD=fixture-database-password
JWT_SECRET=fixture-jwt-secret-at-least-thirty-two-bytes
NVIDIA_API_KEY=fixture-nvidia-key
ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=true
ORYNX_CORS_ALLOWED_ORIGINS=http://localhost:3000
ENV
if ! bash "$VALIDATOR" --file "$DEV" >"$OUTPUT" 2>&1; then
  echo '[FAIL] local development configuration regressed'
  cat "$OUTPUT"
  exit 1
fi
printf '[PASS] local development configuration remains valid\n'

TEMPLATE_OUTPUT="${TMP_DIR}/template.out"
TEMPLATE_PATH="${TMP_DIR}/canonical-placeholder.env"
cat > "$TEMPLATE_PATH" <<'EOF'
POSTGRES_DB=replace_with_db
POSTGRES_USER=replace_with_user
POSTGRES_PASSWORD=replace_with_password
SPRING_DATASOURCE_USERNAME=replace_with_user
SPRING_DATASOURCE_PASSWORD=replace_with_password
NVIDIA_API_KEY=replace_with_nvidia_key
ORYNX_AUTH_JWT_ACTIVE_KEY_ID=replace_with_key_id
ORYNX_AUTH_JWT_PRIVATE_KEY_PATH=replace_with_key_path
ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false
ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED=false
ORYNX_JWT_LEGACY_HS256_ENABLED=false
ORYNX_INTERNAL_SERVICE_AUTH_TOKEN=replace_with_random_32_byte_or_longer_secret
ORYNX_SECRETS_MASTER_KEY=replace_with_master_key
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=replace_with_oauth_state
ORYNX_SECURITY_HSTS_ENABLED=true
ORYNX_AUTH_BOOTSTRAP_ENABLED=false
GOOGLE_OAUTH_CLIENT_ID=replace_with_client_id
GOOGLE_OAUTH_CLIENT_SECRET=replace_with_client_secret
GRAFANA_ADMIN_PASSWORD=replace_with_grafana_password
POSTGRES_MONITOR_PASSWORD=replace_with_monitor_password
EOF
TEMPLATE_HASH="$(sha256sum "$TEMPLATE_PATH" | awk '{print $1}')"
if ! bash "$VALIDATOR" --file "$TEMPLATE_PATH" --template --profile observability >"$TEMPLATE_OUTPUT" 2>&1 ||
  ! grep -Fq 'errors=0 warnings=0' "$TEMPLATE_OUTPUT"; then
  echo '[FAIL] staging template validation failed'
  cat "$TEMPLATE_OUTPUT"
  exit 1
fi
if [[ "$TEMPLATE_HASH" != "$(sha256sum "$TEMPLATE_PATH" | awk '{print $1}')" ]]; then
  echo '[FAIL] staging template validator modified the template'
  exit 1
fi
if grep -Fq 'replace_with_' "$TEMPLATE_OUTPUT"; then
  echo '[FAIL] validator exposed template placeholder values'
  exit 1
fi
if bash "$VALIDATOR" --file "$TEMPLATE_PATH" --production >"$OUTPUT" 2>&1; then
  echo '[FAIL] staging template was accepted as a production configuration'
  exit 1
fi
if ! grep -Fq '[FIX]' "$OUTPUT" || grep -Fq 'replace_with_' "$OUTPUT"; then
  echo '[FAIL] production rejection did not provide safe remediation'
  cat "$OUTPUT"
  exit 1
fi
printf '[PASS] staging template validates without being accepted as production config\n'
