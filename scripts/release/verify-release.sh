#!/usr/bin/env bash
# ==============================================================================
# OrynX Isolated Live Multi-Container Release Verification Suite (Step 38)
# ==============================================================================
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GATEWAY_PORT="${ORYNX_RELVERIFY_GATEWAY_PORT:-18080}"
FRONTEND_PORT="${ORYNX_RELVERIFY_FRONTEND_PORT:-13000}"
STARTUP_TIMEOUT="${ORYNX_RELVERIFY_TIMEOUT:-180}"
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

COMPOSE_ARGS=(
  -p "$PROJECT"
  -f "${REPO_ROOT}/docker-compose.yml"
  -f "${REPO_ROOT}/docker-compose.multi-execution.yml"
  -f "${REPO_ROOT}/docker-compose.release-verify.yml"
)

cleanup() {
  echo "[CLEANUP] Tearing down isolated project ${PROJECT}..."
  docker compose "${COMPOSE_ARGS[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "=== OrynX Isolated Live Release Verification (project=${PROJECT}) ==="
docker compose "${COMPOSE_ARGS[@]}" up -d

DEADLINE=$(( $(date +%s) + STARTUP_TIMEOUT ))
until curl -sf "${GATEWAY_URL}/actuator/health/readiness" >/dev/null 2>&1 && curl -sf "${FRONTEND_URL}/" >/dev/null 2>&1; do
  if (( $(date +%s) >= DEADLINE )); then
    docker compose "${COMPOSE_ARGS[@]}" ps
    echo "[FAIL] Isolated stack did not become ready within ${STARTUP_TIMEOUT}s" >&2
    exit 1
  fi
  sleep 3
done
echo "[PASS] Isolated multi-container stack ready"

bash "${REPO_ROOT}/scripts/smoke/smoke-test.sh" --gateway-url "$GATEWAY_URL" --timeout 60 --allow-localhost
echo "=== STEP 38 LIVE MULTI-CONTAINER RELEASE VERIFICATION PASSED ==="
