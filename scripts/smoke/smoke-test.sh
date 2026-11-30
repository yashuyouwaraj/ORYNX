#!/usr/bin/env bash
# ==============================================================================
# OrynX Live Multi-Container Smoke Test Framework (Step 37 — Hardened)
# ==============================================================================
# Requires explicit --gateway-url and refuses localhost targets unless
# --allow-localhost is explicitly provided.
# ==============================================================================
set -euo pipefail

GATEWAY_URL=""
TIMEOUT_SEC="${ORYNX_SMOKE_TIMEOUT_SEC:-60}"
ALLOW_LOCALHOST="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --gateway-url) GATEWAY_URL="$2"; shift 2 ;;
    --timeout) TIMEOUT_SEC="$2"; shift 2 ;;
    --allow-localhost) ALLOW_LOCALHOST="true"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$GATEWAY_URL" ]]; then
  echo "[ERROR] --gateway-url <url> is required (no implicit localhost default)" >&2
  exit 1
fi

if [[ "$GATEWAY_URL" =~ ^https?://(localhost|127\.0\.0\.1|\[::1\])(:|/|$) && "$ALLOW_LOCALHOST" != "true" ]]; then
  echo "[REFUSED] Smoke test targeting localhost (${GATEWAY_URL}) requires --allow-localhost to avoid mutating a developer's live local stack." >&2
  exit 1
fi

TS="$(date -u +%Y%m%d%H%M%S)"
SMOKE_EMAIL="smoke-${TS}@orynx.local"
SMOKE_PASS="OrynX-Smoke-Passphrase-${TS}!"

echo "=== OrynX Smoke Test (target=${GATEWAY_URL}, timeout=${TIMEOUT_SEC}s) ==="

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

REG_BODY="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/register" \
  -H "Content-Type: application/json" \
  -d "{\"email\":\"${SMOKE_EMAIL}\",\"password\":\"${SMOKE_PASS}\"}")"
if echo "$REG_BODY" | grep -q '\$2a\$'; then
  echo "[FAIL] Registration response leaked password hash!" >&2
  exit 1
fi
echo "[PASS] User registration succeeded without password hash leakage"

LOGIN_BODY="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/login" \
  -H "Content-Type: application/json" \
  -d "{\"email\":\"${SMOKE_EMAIL}\",\"password\":\"${SMOKE_PASS}\"}")"
TOKEN="$(echo "$LOGIN_BODY" | sed -n 's/.*"data":"\([^"]*\)".*/\1/p')"
if [[ -z "$TOKEN" ]]; then
  echo "[FAIL] Failed to extract JWT from login response" >&2
  exit 1
fi
echo "[PASS] Login issued JWT"

curl -sf "${GATEWAY_URL}/api/v1/users/profile" \
  -H "Authorization: Bearer ${TOKEN}" >/dev/null
echo "[PASS] Authenticated /api/v1/users/profile succeeded"

curl -sf -X POST "${GATEWAY_URL}/api/v1/workflows" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Content-Type: application/json" \
  -d "{\"name\":\"smoke-wf-${TS}\",\"goal\":\"Step 37 smoke test\",\"tasks\":[{\"taskKey\":\"smoke-step\",\"name\":\"Smoke Step\"}]}" >/dev/null
curl -sf "${GATEWAY_URL}/api/v1/workflows" \
  -H "Authorization: Bearer ${TOKEN}" >/dev/null
echo "[PASS] Workflow create and list succeeded via Gateway -> Orchestrator"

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
