# Runbook: Deployment & Startup Verification

## 1. Pre-Flight Environment Validation
Before starting OrynX, validate `.env` without printing secrets:
```powershell
.\scripts\ops\validate-env.ps1 -File .env
# Or on Linux/macOS:
bash scripts/ops/validate-env.sh --file .env
```
If enabling `--profile observability`, add `-ObservabilityProfile` / `--profile observability`.

## 2. Compose Configuration Validation
```bash
docker compose config -q
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml config -q
```

## 3. Starting Services
- Single execution instance: `docker compose up -d --build`
- Multi-instance execution plane: `docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml up -d --build`
- With observability stack: `docker compose --profile observability up -d`

## 4. Health & Smoke Verification
1. Check container health: `docker compose ps`
2. Verify Gateway readiness: `curl -sf http://localhost:8080/actuator/health/readiness`
3. Run non-destructive smoke suite (explicit `-AllowLocalhost` required when targeting a local dev stack):
   ```powershell
   .\scripts\smoke\smoke-test.ps1 -GatewayUrl http://localhost:8080 -TimeoutSeconds 60 -AllowLocalhost
   ```

## 5. Startup Failure Troubleshooting
- **Service exits immediately with `JWT_SECRET` error**: Ensure `JWT_SECRET` is >= 32 UTF-8 bytes.
- **`auth-service` fails startup when bootstrap enabled**: Check whether `ORYNX_AUTH_BOOTSTRAP_EMAIL` violates password policy or collides with an existing `USER` account (silent elevation is blocked by design).
- **Flyway invariant failure**: Inspect `docker compose logs <service>` for `SchemaInvariantVerifier` output; do NOT reset production volumes.

## 6. Kubernetes Staging

The staging overlay is `infra/kubernetes/kustomization.yaml`, using values
from `infra/kubernetes/staging`. Its host and public endpoint values are
required operator inputs; no default domain is deployable. The
overlay excludes `15-secrets.template.yaml` and never creates credentials.

### Prepare and validate configuration

1. Copy the public endpoint template and replace every placeholder with the
   same operator-approved HTTPS origin and hostname. This file must contain no
   secrets:
   ```powershell
   Copy-Item .\infra\kubernetes\staging\staging-values.example .\infra\kubernetes\staging\staging-values.env
   ```
2. Supply actual application values via the approved secret manager in `.env.staging`;
   do not copy it to `.env`. Run both production validators and require zero
   errors and warnings:
   ```powershell
   powershell -NoProfile -File .\scripts\ops\validate-env.ps1 -File .env.staging -Production
   bash scripts/ops/validate-env.sh --file .env.staging --production
   ```
3. Validate source manifests and operator-owned URLs, then render the overlay:
   ```powershell
   python .\infra\scripts\validate-kubernetes.py
   python .\infra\scripts\validate-kubernetes.py --staging-values .\infra\kubernetes\staging\staging-values.env --application-env .env.staging
   kubectl kustomize .\infra\kubernetes | Out-Null
   ```
   The first command is offline structural validation only. The second checks
   the hostname, HTTPS origins, exact Google callback/redirect paths, and
   endpoint parity with `.env.staging`. A successful render does not prove DNS,
   TLS, cluster, or application readiness.

The public endpoint values must agree:

| Setting | Required value |
|---|---|
| `STAGING_HOST` | Operator-owned public DNS hostname |
| `STAGING_ORIGIN`, `STAGING_API_BASE_URL`, `STAGING_WS_BASE_URL` | `https://<STAGING_HOST>` |
| `STAGING_GOOGLE_CALLBACK_URL` | `https://<STAGING_HOST>/api/v1/connectors/oauth/google/callback` |
| `STAGING_FRONTEND_REDIRECT_URL` | `https://<STAGING_HOST>/integrations` |
| `STAGING_IMAGE_*` (8 application services) | Registry-qualified immutable image references ending in `@sha256:<64 lowercase hex characters>` |

`NEXT_PUBLIC_API_BASE_URL` and `NEXT_PUBLIC_WS_BASE_URL` are compiled into the
frontend bundle at image-build time. Build and publish the frontend image with
the same approved HTTPS origin:

```powershell
docker build `
  --build-arg "NEXT_PUBLIC_API_BASE_URL=https://$env:STAGING_HOST" `
  --build-arg "NEXT_PUBLIC_WS_BASE_URL=https://$env:STAGING_HOST" `
  --tag $env:ORYNX_FRONTEND_IMAGE .\frontend
```

The overlay replaces the mutable base image tags with those eight
operator-supplied image digests. Build/publish the images through the approved
pipeline and do not deploy mutable `latest` tags.

### Cluster and TLS prerequisites

- Install and verify the NGINX Ingress Controller, a `NetworkPolicy`-enforcing
  CNI, metrics-server for HPAs, and the approved telemetry collector.
- Confirm the target context's API server before any write:
  ```powershell
  kubectl config view --minify --context $env:STAGING_CONTEXT -o 'jsonpath={.clusters[0].cluster.server}'
  ```
  Compare this exact value to the operator-approved staging API server.
- Create namespace `orynx` and label it `orynx.io/environment=staging` only
  after target verification and approval. The deployment script refuses to
  write to an absent or unlabeled namespace.
- Point an A/AAAA record or CNAME for `STAGING_HOST` at the ingress
  load-balancer address. Discover it with:
  ```powershell
  kubectl --context $env:STAGING_CONTEXT -n orynx get ingress orynx-edge-ingress -o wide
  ```
- Provision a valid certificate for that hostname as a TLS Secret named
  `orynx-staging-tls` in namespace `orynx`. External certificate managers are
  supported. Create this Secret only when it does not already exist; do not
  replace or rotate an existing certificate without approval:
  ```powershell
  kubectl --context $env:STAGING_CONTEXT -n orynx create secret tls orynx-staging-tls --cert $env:STAGING_CERT_FILE --key $env:STAGING_KEY_FILE
  ```
- Optional cert-manager resources are under
  `infra/kubernetes/optional-cert-manager/`; they are not in the default
  overlay. They require an approved cert-manager installation/CRDs, an
  operator-supplied contact and hostname, public DNS/HTTP reachability, outbound
  ACME access, and cluster-scoped permission to create `ClusterIssuer`.
  The included issuer targets Let's Encrypt's staging service, whose
  certificates are intentionally not browser-trusted. Use an approved trusted
  issuer or an externally provisioned certificate for browser acceptance.
  Under the namespace default-deny policies, the ingress controller must be
  allowed to reach temporary ACME solver pods.

### Secret and service configuration

Provision the required `postgres-secret`, `orynx-db-secret`,
`auth-service-secret`, `orchestrator-service-secret`,
`execution-service-secret`, `planning-service-secret`, and
`memory-service-secret` using the approved secret manager. The script checks
required keys without displaying values; it also checks that shared internal
tokens and AES master keys agree, that the master key decodes to 32 bytes, and
that the JWT secret is PKCS#8 RSA of at least 2048 bits. Do not apply
`infra/kubernetes/15-secrets.template.yaml`; its values are placeholders.
Keep non-secret `POSTGRES_DB` and service endpoints in ConfigMaps.

The ingress exposes only `/` to `frontend` and `/api` plus `/ws` to
`gateway-service`. The existing frontend and gateway security middleware
provide response headers; gateway HSTS is enabled in its ConfigMap. The exact
Google callback path is preserved. Register that callback and the
`/integrations` redirect with the approved Google OAuth client. GitHub and
Slack callbacks, when enabled, use:

- `https://<STAGING_HOST>/api/v1/connectors/ingress/github/<subscriptionKey>`
- `https://<STAGING_HOST>/api/v1/connectors/ingress/slack/<subscriptionKey>`

The application deployments use the existing readiness/liveness paths and
startup probes. Stateful Postgres, Redis, and Kafka are single-replica
foundation workloads; validate storage classes, persistence, backup, restore,
and recovery objectives before staging. Application pods do not need Kubernetes
API access, so service-account token automount is disabled.

### Validation-only and approved deployment

The deployment script defaults to local validation and does not contact a
cluster. It requires the explicit `staging` target. `-Apply` additionally
requires the real staging `.env.staging`, public values file, both passing
production environment validators, an explicit context/server match, a
pre-labeled staging namespace, all required Secrets, and TLS Secret. It then
requires both `-ConfirmStaging` and PowerShell's `-Confirm` prompt:

```powershell
.\scripts\ops\deploy-staging-k8s.ps1 -Target staging
.\scripts\ops\deploy-staging-k8s.ps1 -Target staging -Apply -ConfirmStaging -Context $env:STAGING_CONTEXT -ExpectedClusterServer $env:STAGING_API_SERVER -Confirm
```

After applying, the script checks deployment and StatefulSet rollouts, pod
readiness, Service endpoints, ingress address, public DNS, trusted HTTPS, and
the exact Google callback route. It does not create, display, or apply Secret
values. It does not migrate or reset databases.

For manual read-only checks:

```powershell
kubectl --context $env:STAGING_CONTEXT -n orynx get deployments,statefulsets,pods,services,endpoints,ingress
Resolve-DnsName $env:STAGING_HOST
curl.exe --head --max-time 15 "https://$env:STAGING_HOST/"
curl.exe --max-time 15 --output NUL --write-out "%{http_code}" "https://$env:STAGING_HOST/api/v1/connectors/oauth/google/callback"
```

The callback request has no OAuth state and may return a client error; it must
not return 404 or 5xx. HTTPS verification must succeed without bypassing
certificate checks. Monitor certificate renewal and alert delivery through the
approved platform.

### Rollback

Keep the previous immutable image set and the previous non-secret values file.
Restore the prior reviewed ConfigMaps/overlay first, then restart workloads;
use the previous deployment revision for image rollback:

```powershell
kubectl --context $env:STAGING_CONTEXT -n orynx rollout undo deployment/gateway-service
```

Repeat for affected Deployments only. Do not delete the namespace or PVCs,
reset databases, or automatically restore over active data. Treat migrations
as forward-only unless a migration explicitly documents a safe reversal.
