# OrynX Step 73 — Kubernetes Deployment Foundations

> Archived foundation notes. Sections below contain historical direct-apply
> examples and are not the staging deployment procedure. Do not use them to
> deploy staging. Use the current [Kubernetes staging runbook](../../runbooks/DeploymentAndStartup.md#6-kubernetes-staging)
> and [staging checklist](../../runbooks/STAGING_DEPLOYMENT_CHECKLIST.md#5-kubernetes-staging-deployment);
> the staging overlay and validation-only script are authoritative.

## 1. Overview
Step 73 adds plain, additive Kubernetes manifests under `infra/kubernetes/` for all currently deployable ORYNX services and foundation infrastructure, preserving existing Docker Compose workflows (`docker-compose.yml`).

### Deployable Inventory
| Component | Kind | Ports | HPA | Ingress |
| :--- | :--- | :--- | :--- | :--- |
| `postgres` (`postgres:17`) | StatefulSet + Service | `5432` | No (stateful) | No |
| `redis` (`redis:7`, AOF) | StatefulSet + Service | `6379` | No (stateful) | No |
| `kafka` (`apache/kafka:3.7.0`, KRaft) | StatefulSet + Service | `9092` (`9093` controller) | No (stateful) | No |
| `auth-service` | Deployment + Service | `8081` (HTTP), `9100` (metrics) | Yes (`1–3`) | No |
| `planning-service` | Deployment + Service | `8083` (HTTP), `9100` (metrics) | Yes (`1–3`) | No |
| `orchestrator-service` | Deployment + Service | `8082` (HTTP/STOMP), `9100` (metrics) | **No** *(see note)* | No |
| `execution-service` | Deployment + Service | `8084` (HTTP), `9100` (metrics) | Yes (`1–4`) | No |
| `gateway-service` | Deployment + Service | `8080` (HTTP/WS), `9100` (metrics) | Yes (`2–4`) | Yes (`/api`, `/ws`) |
| `frontend` | Deployment + Service | `3000` (HTTP) | Yes (`1–3`) | Yes (`/`) |

> **Why `orchestrator-service` omits an HPA:** `orchestrator-service` currently uses Spring's in-memory STOMP `SimpleBroker`. Keep `replicas: 1` until an external STOMP broker relay or Redis pub/sub fan-out is added.
> **Why `runAsNonRoot: true` is omitted on Deployments:** All 6 Dockerfiles already run as non-root (`USER orynx:orynx` or `USER nextjs`), but Kubernetes kubelet rejects `runAsNonRoot: true` when an image specifies a non-numeric `USER` without `runAsUser`. Pin numeric UIDs in the Dockerfiles before enabling `runAsNonRoot: true` and `PodSecurity: restricted`.
> **Why `observability-service` and `task-engine-service` are omitted:** `task-engine-service` is retired as an empty placeholder, not an active or planned deployable service (`orchestrator-service` owns task lifecycle, assignment, and dispatch; `execution-service` owns DAG task execution, handlers, leases/fencing, retries, and runtime behavior). `observability-service` is retired as a placeholder, not an active or planned deployable service (`monitoring/` and in-process OpenTelemetry/Micrometer/Actuator handle telemetry collection, storage, alerting, and dashboards; `orchestrator-service` owns the user-scoped observability API and tenant-scoped trace correlation over `execution_events`). Note: `memory-service` and `realtime-service` were subsequently added as deployable Kubernetes workloads after Step 73.

---

## 2. Manifest Layout
```text
infra/kubernetes/
├── 00-namespace.yaml             # Namespace 'orynx' with Pod Security Admission audit/warn labels
├── 10-configmaps.yaml            # Non-sensitive shared and per-service ConfigMaps
├── 15-secrets.template.yaml      # Placeholder-only Secret templates (DO NOT COMMIT REAL CREDENTIALS)
├── 20-infrastructure/
│   ├── postgres.yaml             # Single-replica StatefulSet + PVC + ClusterIP Service
│   ├── redis.yaml                # Single-replica StatefulSet + PVC + ClusterIP Service
│   └── kafka.yaml                # Single-broker KRaft StatefulSet + PVC + ClusterIP Service
├── 30-services/
│   ├── auth-service.yaml
│   ├── planning-service.yaml
│   ├── orchestrator-service.yaml
│   ├── execution-service.yaml    # Uses Downward API for unique ORYNX_EXECUTION_INSTANCE_ID
│   ├── gateway-service.yaml
│   └── frontend.yaml
├── 40-ingress.yaml               # NGINX edge Ingress (frontend + gateway only; no metrics/datastores)
├── 50-hpa.yaml                   # autoscaling/v2 CPU HPAs for horizontally-safe services
└── 60-network-policies.yaml      # Default-deny baseline + least-privilege service-to-service rules
```

---

## 3. Prerequisites & Secret Provisioning
1. Build or push container images for the 6 deployable services (e.g., `orynx/<service>:latest` or override image tags for your registry).
2. Ensure an NGINX Ingress Controller (`ingress-nginx` namespace), a CNI that enforces `NetworkPolicy`, and `metrics-server` (for HPAs) are installed on the target cluster.
3. **Create Secrets out-of-band** (never commit real credentials into `15-secrets.template.yaml`). Example using `kubectl create secret`:
   ```bash
   kubectl apply -f infra/kubernetes/00-namespace.yaml

   kubectl -n orynx create secret generic postgres-secret \
     --from-literal=POSTGRES_DB=orynx \
     --from-literal=POSTGRES_USER=orynx \
     --from-literal=POSTGRES_PASSWORD='<strong-password>'

   kubectl -n orynx create secret generic orynx-db-secret \
     --from-literal=SPRING_DATASOURCE_USERNAME=orynx \
     --from-literal=SPRING_DATASOURCE_PASSWORD='<strong-password>' \
     --from-literal=SPRING_FLYWAY_USER=orynx \
     --from-literal=SPRING_FLYWAY_PASSWORD='<strong-password>'

   kubectl -n orynx create secret generic auth-service-secret \
     --from-file=ORYNX_AUTH_JWT_PRIVATE_KEY_PEM=/path/to/rsa-private.pem

   kubectl -n orynx create secret generic orchestrator-service-secret \
     --from-literal=ORYNX_SECRETS_MASTER_KEY='<base64-32-byte-key>' \
     --from-literal=ORYNX_INTERNAL_SERVICE_AUTH_TOKEN='<internal-token>' \
     --from-literal=NVIDIA_API_KEY='<nvidia-api-key>'

   kubectl -n orynx create secret generic execution-service-secret \
     --from-literal=ORYNX_SECRETS_MASTER_KEY='<base64-32-byte-key>'

   kubectl -n orynx create secret generic planning-service-secret \
     --from-literal=NVIDIA_API_KEY='<nvidia-api-key>' \
     --from-literal=ORYNX_INTERNAL_SERVICE_AUTH_TOKEN='<internal-token>'
   ```

---

## 4. Apply & Validation Commands
### Validate locally (offline — no cluster required)
```bash
python infra/scripts/validate-kubernetes.py
```

### Validate against a Kubernetes API server (dry-run)
```bash
kubectl apply --dry-run=server -f infra/kubernetes/00-namespace.yaml -f infra/kubernetes/10-configmaps.yaml -f infra/kubernetes/20-infrastructure/ -f infra/kubernetes/30-services/ -f infra/kubernetes/40-ingress.yaml -f infra/kubernetes/50-hpa.yaml -f infra/kubernetes/60-network-policies.yaml
```

### Apply to a target cluster (after provisioning Secrets above)
```bash
kubectl apply -f infra/kubernetes/00-namespace.yaml
kubectl apply -f infra/kubernetes/10-configmaps.yaml
kubectl apply -f infra/kubernetes/20-infrastructure/
kubectl -n orynx rollout status statefulset/postgres statefulset/redis statefulset/kafka
kubectl apply -f infra/kubernetes/30-services/
kubectl apply -f infra/kubernetes/40-ingress.yaml
kubectl apply -f infra/kubernetes/50-hpa.yaml
kubectl apply -f infra/kubernetes/60-network-policies.yaml
```

---

## 5. Safe Teardown
Remove application and policy resources first while preserving PVCs, or delete the entire `orynx` namespace for a clean local teardown:
```bash
# Non-destructive teardown (keeps PVCs in namespace orynx)
kubectl delete -f infra/kubernetes/60-network-policies.yaml --ignore-not-found
kubectl delete -f infra/kubernetes/50-hpa.yaml --ignore-not-found
kubectl delete -f infra/kubernetes/40-ingress.yaml --ignore-not-found
kubectl delete -f infra/kubernetes/30-services/ --ignore-not-found
kubectl delete -f infra/kubernetes/20-infrastructure/ --ignore-not-found
kubectl delete -f infra/kubernetes/10-configmaps.yaml --ignore-not-found

# Full local cluster cleanup (DESTRUCTIVE: removes PVCs and Secrets in namespace orynx)
# kubectl delete namespace orynx
```
