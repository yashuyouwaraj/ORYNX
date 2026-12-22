# ORYNX Staging Operator Input Specification

This document lists every operator-owned staging input. It contains variable
names and requirements only. It contains no credentials or generated secrets.

## 1. Public endpoints and DNS

| Input | Required value |
|---|---|
| `STAGING_HOST` | Approved public DNS hostname; lowercase; no localhost, `.local`, `.test`, `.invalid`, or `.example` |
| DNS A/AAAA or CNAME | Points the hostname to the staging ingress load balancer |
| `STAGING_ORIGIN` | `https://<STAGING_HOST>` |
| `STAGING_API_BASE_URL` | `https://<STAGING_HOST>` |
| `STAGING_WS_BASE_URL` | `https://<STAGING_HOST>` |
| `STAGING_GOOGLE_CALLBACK_URL` | `https://<STAGING_HOST>/api/v1/connectors/oauth/google/callback` |
| `STAGING_FRONTEND_REDIRECT_URL` | `https://<STAGING_HOST>/integrations` |

Register all public endpoints with the approved DNS provider. Record the
ingress address, DNS record type, TTL, owner, and change approval.

## 2. TLS

Operator supplies:

- TLS certificate chain for `STAGING_HOST`.
- Matching TLS private key.
- Certificate expiry and renewal owner.
- The name of the approved certificate issuer or certificate manager.

Kubernetes Secret:

- Name: `orynx-staging-tls`
- Namespace: `orynx`
- Type: `kubernetes.io/tls`
- Keys: `tls.crt`, `tls.key`

Do not place private-key material in Git or in staging-values files.

## 3. Kubernetes target

| Input | Required value |
|---|---|
| Staging kube-context | Explicit operator-approved context |
| Staging API server | Exact `https://` server URL approved for this context |
| Namespace | `orynx` |
| Namespace label | `orynx.io/environment=staging` |
| Ingress controller | Approved NGINX ingress implementation |
| CNI | NetworkPolicy-capable staging CNI |

The context name must not identify production. The API server and namespace
label are fail-close deployment gates.

## 4. Container registry

Operator supplies:

- Registry hostname and repository.
- Approved read credential or workload identity.
- Optional pull Secret name.
- Architecture target; confirm amd64 or arm64 compatibility for every node.

Required staging image settings:

- `STAGING_IMAGE_AUTH_SERVICE`
- `STAGING_IMAGE_EXECUTION_SERVICE`
- `STAGING_IMAGE_FRONTEND`
- `STAGING_IMAGE_GATEWAY_SERVICE`
- `STAGING_IMAGE_MEMORY_SERVICE`
- `STAGING_IMAGE_ORCHESTRATOR_SERVICE`
- `STAGING_IMAGE_PLANNING_SERVICE`
- `STAGING_IMAGE_REALTIME_SERVICE`

Each value must be repository-qualified and immutable:

```text
<registry>/<repository>/orynx/<service>@sha256:<64 hexadecimal characters>
```

Do not use tags or mutable digests.

## 5. Environment and application secrets

The protected `.env.staging` file is operator supplied. It must contain:

| Variable | Requirement |
|---|---|
| `POSTGRES_DB` | Approved staging database name |
| `POSTGRES_USER` | PostgreSQL application role |
| `POSTGRES_PASSWORD` | Operator-managed PostgreSQL password |
| `SPRING_DATASOURCE_USERNAME` | Matching Spring datasource role |
| `SPRING_DATASOURCE_PASSWORD` | Matching Spring datasource password |
| `SPRING_FLYWAY_USER` | Optional separate migration role |
| `SPRING_FLYWAY_PASSWORD` | Optional matching migration password |
| `NVIDIA_API_KEY` | Approved staging provider credential |
| `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` | Valid PKCS#8 RSA key, 2048 bits or larger |
| `ORYNX_AUTH_JWT_ACTIVE_KEY_ID` | Stable key ID across auth restarts |
| `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED` | Must be `false` |
| `ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED` | Must be `false` |
| `ORYNX_JWT_LEGACY_HS256_ENABLED` | Must be `false` |
| `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` | At least 32 UTF-8 bytes |
| `ORYNX_SECRETS_MASTER_KEY` | 32-byte AES key, base64 or exactly 32 UTF-8 bytes |
| `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` | At least 32 UTF-8 bytes |
| `GOOGLE_OAUTH_CLIENT_ID` | Approved staging Google OAuth client ID |
| `GOOGLE_OAUTH_CLIENT_SECRET` | Approved staging Google OAuth client secret |
| `ORYNX_CORS_ALLOWED_ORIGINS` | Exact HTTPS frontend origin(s) |
| `WEBSOCKET_ALLOWED_ORIGINS` | Exact HTTPS frontend origin(s) |
| `NEXT_PUBLIC_API_BASE_URL` | Exact staging API origin |
| `NEXT_PUBLIC_WS_BASE_URL` | Exact staging WebSocket origin |
| `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` | Exact staging callback URL |
| `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` | Exact staging integrations URL |
| `ORYNX_SECURITY_HSTS_ENABLED` | Must be `true` |
| `ORYNX_AUTH_BOOTSTRAP_ENABLED` | Must be `false` |

Optional registry variables used by the Secret provisioning script:

- `REGISTRY_SERVER`
- `REGISTRY_USERNAME`
- `REGISTRY_PASSWORD`

Supplying one registry variable without the other two is invalid.

## 6. Kubernetes Secret inventory

| Secret | Required keys |
|---|---|
| `postgres-secret` | `POSTGRES_USER`, `POSTGRES_PASSWORD` |
| `orynx-db-secret` | `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` |
| `auth-service-secret` | `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` |
| `orchestrator-service-secret` | Shared master key, internal token, NVIDIA key, OAuth state secret, Google client ID/secret |
| `execution-service-secret` | Shared master key and internal token |
| `planning-service-secret` | NVIDIA key and internal token |
| `memory-service-secret` | Internal token |
| `orynx-staging-tls` | `tls.crt`, `tls.key` |
| Optional registry pull Secret | Docker registry auth; default name `orynx-registry-pull` |

The provisioning script validates names and types without displaying Secret data.

## 7. Storage and data infrastructure

Operator supplies:

- Approved storage class name.
- PostgreSQL, Redis, and Kafka PVC sizes.
- `STAGING_STORAGE_CLASS`
- `STAGING_POSTGRES_STORAGE_GIB`
- `STAGING_REDIS_STORAGE_GIB`
- `STAGING_KAFKA_STORAGE_GIB`
- `STAGING_REGISTRY_PULL_SECRET`
- `STAGING_RECOVERY_EVIDENCE_FILE`
- Volume expansion policy.
- Backup frequency and retention.
- RPO and RTO targets.
- Restore approval owner.
- Migration freeze window.
- Monitoring and alert recipients.

Current staging manifests are single-replica foundations. They are not a
high-availability guarantee. PostgreSQL, Redis, and Kafka each require explicit
approval of capacity, persistence, backup, restore, and recovery procedures.

## 8. Observability and backup

Optional observability secrets:

- `GRAFANA_ADMIN_PASSWORD`
- `POSTGRES_MONITOR_PASSWORD`

Operator records:

- Log, metric, and trace retention.
- PostgreSQL backup ID and checksum.
- Restore-drill evidence.
- Alert delivery destination.
- Backup owner and on-call escalation.
