#!/usr/bin/env bash
# ==============================================================================
# OrynX Live Multi-Container Smoke Test Framework (Step 37)
# ==============================================================================
# Validates a running OrynX Compose stack end-to-end through Gateway:
#   1. Gateway & Auth health probes
#   2. User registration (Step 36 strong password policy, no hash leakage)
#   3. Login & hardened JWT issuance
#   4. Authenticated profile check
#   5. Workflow creation & listing
#   6. Logout & immediate token revocation verification
#
# Non-destructive: creates a unique timestamped smoke user and cleans up only
# its own test session. Never drops or modifies existing developer data.
# ==============================================================================
set -euo pipefail

GATEWAY_URL="${ORYNX_SMOKE_GATEWAY_URL:-http://localhost:8080}"
TIMEOUT_SEC="${ORYNX_SMOKE_TIMEOUT_SEC:-60}"
TS="$(date -u +%Y%m%d%H%M%S)"
SMOKE_EMAIL="smoke-${TS}@orynx.local"
SMOKE_PASS="OrynX-Smoke-Passphrase-${TS}!"

echo "=== OrynX Smoke Test (target=${GATEWAY_URL}, timeout=${TIMEOUT_SEC}s) ==="

# 1. Wait for Gateway health
DEADLINE=$(( $(date +%s) + TIMEOUT_SEC ))
until curl -sf "${GATEWAY_URL}/actuator/health/readiness" >/dev/null 2>&1; do
  if (( $(date +%s) >= DEADLINE )); then
    echo "[FAIL] Gateway readiness probe timed out after ${TIMEOUT_SEC}s" >&2
    exit 1
  fi
  sleep 2
done
echo "[PASS] Gateway readiness probe UP"

curl -sf "${GATEWAY_URL}/api/v1/auth/health" >/dev/null
echo "[PASS] Auth service health reachable via Gateway"

# 2. Register smoke user
REG_BODY="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/register" \
  -H "Content-Type: application/json" \
  -d "{\"email\":\"${SMOKE_EMAIL}\",\"password\":\"${SMOKE_PASS}\"}")"
if echo "$REG_BODY" | grep -q '\$2a\$'; then
  echo "[FAIL] Registration response leaked password hash!" >&2
  exit 1
fi
echo "[PASS] User registration succeeded without password hash leakage"

# 3. Login & extract JWT
LOGIN_BODY="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/login" \
  -H "Content-Type: application/json" \
  -d "{\"email\":\"${SMOKE_EMAIL}\",\"password\":\"${SMOKE_PASS}\"}")"
TOKEN="$(echo "$LOGIN_BODY" | sed -n 's/.*"data":"\([^"]*\)".*/\1/p')"
if [[ -z "$TOKEN" ]]; then
  echo "[FAIL] Failed to extract JWT from login response" >&2
  exit 1
fi
echo "[PASS] Login issued JWT"

# 4. Authenticated profile check
curl -sf "${GATEWAY_URL}/api/v1/users/profile" \
  -H "Authorization: Bearer ${TOKEN}" >/dev/null
echo "[PASS] Authenticated /api/v1/users/profile succeeded"

# 5. Create & list workflow via Gateway -> Orchestrator
WF_BODY="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/workflows" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Content-Type: application/json" \
  -d "{\"name\":\"smoke-wf-${TS}\",\"description\":\"Step 37 smoke test\"}")"
echo "[PASS] Workflow created via Gateway -> Orchestrator"

curl -sf "${GATEWAY_URL}/api/v1/workflows" \
  -H "Authorization: Bearer ${TOKEN}" >/dev/null
echo "[PASS] Workflow list retrieved via Gateway -> Orchestrator"

# 6. Logout & confirm revoked token rejected on auth-service
curl -sf -X POST "${GATEWAY_URL}/api/v1/users/logout" \
  -H "Authorization: Bearer ${TOKEN}" >/dev/null
HTTP_AFTER_LOGOUT="$(curl -s -o /dev/null -w "%{http_code}" "${GATEWAY_URL}/api/v1/users/profile" \
  -H "Authorization: Bearer ${TOKEN}")"
if [[ "$HTTP_AFTER_LOGOUT" != "401" ]]; then
  echo "[FAIL] Expected 401 after logout on /api/v1/users/profile, got ${HTTP_AFTER_LOGOUT}" >&2
  exit 1
fi
echo "[PASS] Logout revoked JWT (subsequent /profile returned 401)"
echo "=== OrynX Smoke Test PASSED ==="
