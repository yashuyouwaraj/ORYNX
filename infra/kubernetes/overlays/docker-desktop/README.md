# ORYNX Docker Desktop Local Kubernetes Overlay

Local development/staging overlay using the existing Docker Desktop Kubernetes cluster (`docker-desktop`, API server `https://127.0.0.1:6443`) and locally built ORYNX images.

- No Ingress controller, TLS secret, or external hostname is configured here.
- No external container registry or `imagePullSecrets` are used.
- No production credentials or `.env` files are read by these scripts.
- Existing `hostpath` StorageClass and base PVC claim template names (`postgres-data`, `redis-data`, `kafka-data`) are preserved.
- Excluded from this local overlay: `40-ingress.yaml`, `50-hpa.yaml`, `50-pod-disruption-budgets.yaml`, `60-network-policies.yaml`.

## Prerequisites

1. Canonical variable inventory lives in root `.env` (`ORYNX_ENV=local` for Compose).
2. Isolated local Kubernetes secrets live outside the repository at `%USERPROFILE%\.orynx\secrets\docker-desktop.secrets.env`. Select and inspect safely via:
   ```powershell
   powershell -NoProfile -File scripts/ops/select-env.ps1 -Environment docker-desktop
   ```
3. Confirm images exist locally in Docker Desktop daemon (shared with kubelet via `docker://29.8.1`).

## Commands

Validate local images only:

```powershell
powershell -NoProfile -File scripts/ops/verify-local-images.ps1
```

Preflight validation (read-only, no cluster mutation):

```powershell
powershell -NoProfile -File scripts/ops/deploy-local-k8s.ps1 -EnvironmentFile "$env:USERPROFILE\.orynx\secrets\docker-desktop.secrets.env"
```

Provision local Kubernetes Secrets (dry-run first, then explicit create):

```powershell
powershell -NoProfile -File scripts/ops/provision-local-secrets.ps1 -EnvironmentFile "$env:USERPROFILE\.orynx\secrets\docker-desktop.secrets.env" -DryRun
powershell -NoProfile -File scripts/ops/provision-local-secrets.ps1 -EnvironmentFile "$env:USERPROFILE\.orynx\secrets\docker-desktop.secrets.env" -ConfirmCreate
```

Deploy to Docker Desktop Kubernetes (explicit confirmation required; never deletes PVCs):

```powershell
powershell -NoProfile -File scripts/ops/deploy-local-k8s.ps1 -EnvironmentFile "$env:USERPROFILE\.orynx\secrets\docker-desktop.secrets.env" -Apply -ConfirmLocal
```

## Local Access via `kubectl port-forward`

No Ingress is installed. Run these in separate terminals after rollout completes:

- Frontend (`http://localhost:3000`):
  ```powershell
  kubectl --context=docker-desktop -n orynx port-forward svc/frontend 3000:3000
  ```
- Gateway API & WebSocket (`http://localhost:8080`, `ws://localhost:8080/ws`):
  ```powershell
  kubectl --context=docker-desktop -n orynx port-forward svc/gateway-service 8080:8080
  ```

### Endpoints (via port-forward)

- Frontend UI: `http://localhost:3000`
- Gateway API: `http://localhost:8080/api/...`
- WebSocket (routed through gateway to `realtime-service:8085`): `ws://localhost:8080/ws` (or SockJS `http://localhost:8080/ws`)
- Gateway readiness: `http://localhost:8080/actuator/health/readiness`
- Gateway liveness: `http://localhost:8080/actuator/health/liveness`
- Internal backend health (only if individually port-forwarded):
  - `svc/auth-service` (`8081`): `/actuator/health/readiness`, `/actuator/health/liveness`
  - `svc/orchestrator-service` (`8082`): `/actuator/health/readiness`, `/actuator/health/liveness`
  - `svc/planning-service` (`8083`): `/actuator/health/readiness`, `/actuator/health/liveness`
  - `svc/execution-service` (`8084`): `/actuator/health/readiness`, `/actuator/health/liveness`
  - `svc/realtime-service` (`8085`): `/actuator/health/readiness`, `/actuator/health/liveness`
  - `svc/memory-service` (`8086`): `/actuator/health/readiness`, `/actuator/health/liveness`

Note: `frontend` image bakes `NEXT_PUBLIC_API_BASE_URL` and `NEXT_PUBLIC_WS_BASE_URL` defaulting to `http://localhost:8080`, matching the `gateway-service` port-forward and `frontend-config` ConfigMap patch.

## Cleanup Safety

To stop workloads without deleting persistent data (`postgres-data-postgres-0`, `redis-data-redis-0`, `kafka-data-kafka-0`), scale deployments/statefulsets to 0. Never run `kubectl delete pvc` or `kubectl delete ns orynx` unless you intentionally want to destroy local databases and volumes.
