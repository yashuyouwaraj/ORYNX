#!/usr/bin/env bash
# ==============================================================================
# OrynX Isolated Live Multi-Container Release Verification Suite (Step 38)
# ==============================================================================
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GATEWAY_PORT="${ORYNX_RELVERIFY_GATEWAY_PORT:-18080}"
FRONTEND_PORT="${ORYNX_RELVERIFY_FRONTEND_PORT:-13000}"
STARTUP_TIMEOUT="${ORYNX_RELVERIFY_TIMEOUT:-240}"
BUILD_FLAG=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --gateway-port) GATEWAY_PORT="$2"; shift 2 ;;
    --frontend-port) FRONTEND_PORT="$2"; shift 2 ;;
    --timeout) STARTUP_TIMEOUT="$2"; shift 2 ;;
    --build) BUILD_FLAG="--build"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

TS="$(date -u +%Y%m%d%H%M%S)"
PROJECT="orynx-relverify-${TS}"
GATEWAY_URL="http://127.0.0.1:${GATEWAY_PORT}"
FRONTEND_URL="http://127.0.0.1:${FRONTEND_PORT}"

RAND_HEX="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
export POSTGRES_DB="orynx_relverify"
export POSTGRES_USER="postgres"
export POSTGRES_PASSWORD="pg-${RAND_HEX}"
export SPRING_DATASOURCE_USERNAME="postgres"
export SPRING_DATASOURCE_PASSWORD="pg-${RAND_HEX}"
export JWT_SECRET="relverify-jwt-secret-${RAND_HEX}-38!!"
export NVIDIA_API_KEY="relverify-placeholder-nvidia-key"
export OTEL_JAVAAGENT_ENABLED="false"
export ORYNX_RELVERIFY_GATEWAY_PORT="${GATEWAY_PORT}"
export ORYNX_RELVERIFY_FRONTEND_PORT="${FRONTEND_PORT}"
export ORYNX_RELVERIFY_SUBNET="172.29.38.0/24"
export ORYNX_MONITORING_NETWORK_PREFIX="172.29.38."
export ORYNX_AUTH_BOOTSTRAP_ENABLED="false"
export ORYNX_AUTH_JWT_ACTIVE_KEY_ID="relverify-key-${TS}"
export ORYNX_AUTH_JWT_PRIVATE_KEY_PEM="$(openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null)"
export ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED="false"
export ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED="false"
export ORYNX_JWT_LEGACY_HS256_ENABLED="false"

COMPOSE_ARGS=(
  -p "$PROJECT"
  -f "${REPO_ROOT}/docker-compose.yml"
  -f "${REPO_ROOT}/docker-compose.multi-execution.yml"
  -f "${REPO_ROOT}/docker-compose.release-verify.yml"
)

cleanup() {
  echo "[CLEANUP] Tearing down isolated project ${PROJECT} (developer live stack untouched)..."
  docker compose "${COMPOSE_ARGS[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "=== OrynX Isolated Live Release Verification (project=${PROJECT}) ==="
docker compose "${COMPOSE_ARGS[@]}" up -d ${BUILD_FLAG}

echo "[1/5] Waiting for all 10 isolated containers to report healthy (timeout=${STARTUP_TIMEOUT}s)..."
REQUIRED=(postgres redis kafka auth-service orchestrator-service planning-service execution-service execution-service-2 gateway-service frontend)
DEADLINE=$(( $(date +%s) + STARTUP_TIMEOUT ))
while true; do
  HEALTHY=0
  for svc in "${REQUIRED[@]}"; do
    cid="$(docker compose "${COMPOSE_ARGS[@]}" ps -q "$svc" 2>/dev/null || true)"
    if [[ -n "$cid" ]] && [[ "$(docker inspect -f '{{.State.Health.Status}}' "$cid" 2>/dev/null || true)" == "healthy" ]]; then
      HEALTHY=$((HEALTHY + 1))
    fi
  done
  if (( HEALTHY == ${#REQUIRED[@]} )); then break; fi
  if (( $(date +%s) >= DEADLINE )); then
    docker compose "${COMPOSE_ARGS[@]}" ps
    echo "[FAIL] Timed out waiting for all ${#REQUIRED[@]} services to become healthy (healthy=${HEALTHY})" >&2
    exit 1
  fi
  sleep 3
done
echo "[PASS] All ${#REQUIRED[@]} isolated containers healthy (including execution-service & execution-service-2)"

echo "[2/5] Running Step 37 hardened smoke test against isolated Gateway (${GATEWAY_URL})..."
bash "${REPO_ROOT}/scripts/smoke/smoke-test.sh" --gateway-url "$GATEWAY_URL" --timeout 60 --allow-localhost

echo "[3/5] Running cross-service security boundary & frontend reachability checks..."
[[ "$(curl -s -o /dev/null -w "%{http_code}" "${FRONTEND_URL}/")" == "200" ]] || { echo "[FAIL] Frontend not HTTP 200" >&2; exit 1; }
[[ "$(curl -s -o /dev/null -w "%{http_code}" "${GATEWAY_URL}/api/v1/workflows")" == "401" ]] || { echo "[FAIL] Expected 401 for anonymous" >&2; exit 1; }
[[ "$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer malformed.jwt.token" "${GATEWAY_URL}/api/v1/workflows")" == "401" ]] || { echo "[FAIL] Expected 401 for malformed JWT" >&2; exit 1; }
ACT_CODE="$(curl -s -o /dev/null -w "%{http_code}" "${GATEWAY_URL}/actuator/env")"
[[ "$ACT_CODE" == "401" || "$ACT_CODE" == "403" || "$ACT_CODE" == "404" ]] || { echo "[FAIL] /actuator/env returned ${ACT_CODE}" >&2; exit 1; }

USER_EMAIL="relverify-user-${TS}@orynx.local"
USER_PASS="RelVerify-Strong-Passphrase-${TS}!"
curl -sf -X POST "${GATEWAY_URL}/api/v1/users/register" -H "Content-Type: application/json" -d "{\"email\":\"${USER_EMAIL}\",\"password\":\"${USER_PASS}\"}" >/dev/null
TOK="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/login" -H "Content-Type: application/json" -d "{\"email\":\"${USER_EMAIL}\",\"password\":\"${USER_PASS}\"}" | sed -n 's/.*"data":"\([^"]*\)".*/\1/p')"
[[ -n "$TOK" ]] || { echo "[FAIL] Missing JWT" >&2; exit 1; }
[[ "$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer ${TOK}" "${GATEWAY_URL}/api/v1/admin/outbox/orchestrator/summary")" == "403" ]] || { echo "[FAIL] Expected 403 for USER on admin endpoint" >&2; exit 1; }
JWKS_JSON="$(curl -sf "${GATEWAY_URL}/.well-known/jwks.json")"
echo "$JWKS_JSON" | grep -q '"alg":"RS256"' || { echo "[FAIL] JWKS missing RS256 key" >&2; exit 1; }
if echo "$JWKS_JSON" | grep -q '"d":'; then echo "[FAIL] JWKS exposed private parameter" >&2; exit 1; fi
REV_EMAIL="relverify-rev-${TS}@orynx.local"
curl -sf -X POST "${GATEWAY_URL}/api/v1/users/register" -H "Content-Type: application/json" -d "{\"email\":\"${REV_EMAIL}\",\"password\":\"${USER_PASS}\"}" >/dev/null
REV_TOK="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/login" -H "Content-Type: application/json" -d "{\"email\":\"${REV_EMAIL}\",\"password\":\"${USER_PASS}\"}" | sed -n 's/.*"data":"\([^"]*\)".*/\1/p')"
curl -sf -X POST "${GATEWAY_URL}/api/v1/users/logout" -H "Authorization: Bearer ${REV_TOK}" >/dev/null
[[ "$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer ${REV_TOK}" "${GATEWAY_URL}/api/v1/workflows")" == "401" ]] || { echo "[FAIL] Expected revoked JWT to return 401" >&2; exit 1; }
echo "[PASS] Security boundaries & Step 39 RS256/JWKS/Redis-revocation verified (frontend=200, anon=401, malformed=401, actuator/env blocked, USER->admin=403, distributed-logout=401)"

echo "[4/5] Running live end-to-end diamond DAG workflow, ownership & cancel checks..."
WF_ID="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/workflows" -H "Authorization: Bearer ${TOK}" -H "Content-Type: application/json" \
  -d "{\"name\":\"relverify-wf-${TS}\",\"goal\":\"Step 38 live DAG\",\"tasks\":[{\"taskKey\":\"step-a\",\"name\":\"A\",\"taskType\":\"NOOP\"},{\"taskKey\":\"step-b\",\"name\":\"B\",\"taskType\":\"NOOP\",\"dependsOn\":[\"step-a\"]},{\"taskKey\":\"step-c\",\"name\":\"C\",\"taskType\":\"NOOP\",\"dependsOn\":[\"step-a\"]},{\"taskKey\":\"step-d\",\"name\":\"D\",\"taskType\":\"NOOP\",\"dependsOn\":[\"step-b\",\"step-c\"]}]}" \
  | sed -n 's/.*"id":\([0-9]*\).*/\1/p' | head -n 1)"
[[ -n "$WF_ID" ]] || { echo "[FAIL] Failed to create workflow" >&2; exit 1; }

OTHER_EMAIL="relverify-other-${TS}@orynx.local"
curl -sf -X POST "${GATEWAY_URL}/api/v1/users/register" -H "Content-Type: application/json" -d "{\"email\":\"${OTHER_EMAIL}\",\"password\":\"${USER_PASS}\"}" >/dev/null
OTHER_TOK="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/users/login" -H "Content-Type: application/json" -d "{\"email\":\"${OTHER_EMAIL}\",\"password\":\"${USER_PASS}\"}" | sed -n 's/.*"data":"\([^"]*\)".*/\1/p')"
OWN_CODE="$(curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer ${OTHER_TOK}" "${GATEWAY_URL}/api/v1/workflows/${WF_ID}")"
[[ "$OWN_CODE" == "403" || "$OWN_CODE" == "404" ]] || { echo "[FAIL] Cross-user ownership failed (${OWN_CODE})" >&2; exit 1; }

curl -sf -X PATCH "${GATEWAY_URL}/api/v1/workflows/${WF_ID}/start" -H "Authorization: Bearer ${TOK}" >/dev/null
WF_DEADLINE=$(( $(date +%s) + 90 ))
while true; do
  WF_JSON="$(curl -sf -H "Authorization: Bearer ${TOK}" "${GATEWAY_URL}/api/v1/workflows/${WF_ID}")"
  if echo "$WF_JSON" | grep -q '"status":"COMPLETED"'; then break; fi
  if echo "$WF_JSON" | grep -qE '"status":"(FAILED|CANCELLED)"'; then echo "[FAIL] Workflow ended unexpectedly: $WF_JSON" >&2; exit 1; fi
  if (( $(date +%s) >= WF_DEADLINE )); then echo "[FAIL] Workflow ${WF_ID} timed out: $WF_JSON" >&2; exit 1; fi
  sleep 1
done
echo "[PASS] Diamond DAG workflow id=${WF_ID} COMPLETED with ownership enforced"

echo "[5/5] Controlled multi-instance execution failover & recovery experiment..."
docker compose "${COMPOSE_ARGS[@]}" stop execution-service-2 >/dev/null
WF_ID2="$(curl -sf -X POST "${GATEWAY_URL}/api/v1/workflows" -H "Authorization: Bearer ${TOK}" -H "Content-Type: application/json" \
  -d "{\"name\":\"relverify-failover-${TS}\",\"goal\":\"Failover test\",\"tasks\":[{\"taskKey\":\"f1\",\"name\":\"F1\",\"taskType\":\"NOOP\"},{\"taskKey\":\"f2\",\"name\":\"F2\",\"taskType\":\"NOOP\",\"dependsOn\":[\"f1\"]}]}" \
  | sed -n 's/.*"id":\([0-9]*\).*/\1/p' | head -n 1)"
curl -sf -X PATCH "${GATEWAY_URL}/api/v1/workflows/${WF_ID2}/start" -H "Authorization: Bearer ${TOK}" >/dev/null
WF2_DEADLINE=$(( $(date +%s) + 60 ))
until curl -sf -H "Authorization: Bearer ${TOK}" "${GATEWAY_URL}/api/v1/workflows/${WF_ID2}" | grep -q '"status":"COMPLETED"'; do
  if (( $(date +%s) >= WF2_DEADLINE )); then echo "[FAIL] Failover workflow ${WF_ID2} timed out" >&2; exit 1; fi
  sleep 1
done
docker compose "${COMPOSE_ARGS[@]}" start execution-service-2 >/dev/null
REC_DEADLINE=$(( $(date +%s) + 60 ))
cid2="$(docker compose "${COMPOSE_ARGS[@]}" ps -q execution-service-2)"
until [[ "$(docker inspect -f '{{.State.Health.Status}}' "$cid2" 2>/dev/null || true)" == "healthy" ]]; do
  if (( $(date +%s) >= REC_DEADLINE )); then echo "[FAIL] execution-service-2 failed to recover healthy" >&2; exit 1; fi
  sleep 2
done
echo "[PASS] Controlled failover & recovery verified (wfId2=${WF_ID2} COMPLETED; execution-service-2 recovered healthy)"
echo "=== STEP 38 LIVE MULTI-CONTAINER RELEASE VERIFICATION PASSED ==="
