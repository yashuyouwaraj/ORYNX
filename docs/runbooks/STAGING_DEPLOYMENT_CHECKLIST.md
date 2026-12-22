# ORYNX Controlled Staging Deployment Checklist

This checklist prepares an operator-authorized staging deployment. It does
not authorize or perform deployment. Do not commit deployment secrets, change
live provider settings, or target production while completing it.

## Ordered operator provisioning procedure

Follow this sequence. Stop after any failed validation or missing approval.

1. Obtain the approved staging hostname and documented DNS owner.
2. Configure DNS for the ingress load balancer address.
   ```powershell
   Resolve-DnsName -Name <approved-staging-hostname>
   ```
3. Provision the TLS chain and private key, then create/verify the Kubernetes
   TLS Secret through the provisioning script.
4. Copy `.env.staging.example` to `.env.staging` and supply only protected,
   operator-approved values. Never commit or print this file.
5. Copy `infra/kubernetes/staging/staging-values.example` to
   `infra/kubernetes/staging/staging-values.env` and supply public endpoints and
   immutable image references.
6. Build or obtain the approved immutable image set. Do not tag, publish, or
   overwrite a registry image during this procedure.
7. Provision Secrets read-only-first, then explicitly:
   ```powershell
   .\scripts\ops\provision-staging-secrets.ps1 `
     -Target staging `
     -Context $env:STAGING_CONTEXT `
     -ExpectedClusterServer $env:STAGING_API_SERVER `
     -Namespace orynx `
     -EnvironmentFile .\.env.staging `
     -TLSCertFile <approved-certificate-chain.pem> `
     -TLSKeyFile <approved-private-key.pem> `
     -RegistryPullSecretName orynx-registry-pull `
     -DryRun
   ```
   Apply only after operator review:
   ```powershell
   .\scripts\ops\provision-staging-secrets.ps1 `
     -Target staging `
     -Context $env:STAGING_CONTEXT `
     -ExpectedClusterServer $env:STAGING_API_SERVER `
     -Namespace orynx `
     -EnvironmentFile .\.env.staging `
     -TLSCertFile <approved-certificate-chain.pem> `
     -TLSKeyFile <approved-private-key.pem> `
     -RegistryPullSecretName orynx-registry-pull `
     -ConfirmCreate
   ```
   Add `-ConfirmOverwrite` only when an existing Secret was reviewed and
   approved for replacement.
8. Verify registry access and immutable images:
   ```powershell
   .\scripts\ops\verify-staging-images.ps1 `
     -StagingValues .\infra\kubernetes\staging\staging-values.env `
     -VerifyArchitecture
   ```
9. Verify storage class, PVC sizes, backup configuration, restore procedure,
   migration freeze window, RPO, RTO, and alerting.
10. Verify the Kubernetes context and namespace:
   ```powershell
   kubectl config current-context
   kubectl --context $env:STAGING_CONTEXT get namespace orynx `
     -o jsonpath='{.metadata.labels.orynx\.io/environment}'
   kubectl --context $env:STAGING_CONTEXT get storageclass
   ```
11. Run both production environment validators:
   ```powershell
   powershell -NoProfile -File .\scripts\ops\validate-env.ps1 `
     -File .env.staging -Production
   ```
   ```bash
   bash scripts/ops/validate-env.sh --file .env.staging --production
   ```
12. Run Kubernetes and Kustomize offline validation:
   ```powershell
   python .\infra\scripts\validate-kubernetes.py
   python .\infra\scripts\validate-kubernetes.py `
     --staging-values .\infra\kubernetes\staging\staging-values.env `
     --application-env .env.staging
   kubectl kustomize .\infra\kubernetes | Out-Null
   .\scripts\ops\deploy-staging-k8s.ps1 -Target staging
   ```
13. Run read-only cluster preflight. Do not apply manifests.
14. Request explicit deployment authorization. Deployment is a separate action:
   ```powershell
   .\scripts\ops\deploy-staging-k8s.ps1 `
     -Target staging -Apply -ConfirmStaging `
     -Context $env:STAGING_CONTEXT `
     -ExpectedClusterServer $env:STAGING_API_SERVER -Confirm
   ```

## 1. Operator-owned inputs

- [ ] Use the tracked, secret-free `.env.staging.example` as the variable
  inventory. Copy it to an ignored `.env.staging`; do not overwrite `.env` or
  commit either file with supplied values.
- [ ] Choose one operator-owned public staging hostname and configure it through
  `infra/kubernetes/staging/staging-values.env`; do not hardcode a domain in
  the base manifests.
- [ ] Configure DNS, TLS certificate issuance/renewal, and HTTP-to-HTTPS
  redirection. The staging overlay references TLS Secret
  `orynx-staging-tls`; provision it before applying the overlay.
- [ ] Put database, Redis, Kafka, JWT, encryption, OAuth, and monitoring secrets
  in the deployment secret manager. Do not put secret values in Git or this
  checklist.
- [ ] Confirm an authorized staging account and a dedicated test identity for
  provider acceptance. Keep production user data and channels out of test runs.

## 2. Production-mode configuration gate

Set the following in the staging secret/configuration store using the operator's
real values:

- [ ] Set `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`,
  `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, and
  `NVIDIA_API_KEY` for the actual staging resources.
- [ ] Persistent `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` or
  `ORYNX_AUTH_JWT_PRIVATE_KEY_PATH`; keep
  `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false`.
- [ ] `ORYNX_AUTH_JWT_ACTIVE_KEY_ID` stable across auth-service restarts; legacy
  HS256 verification/signing disabled.
- [ ] `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` with at least 32 bytes.
- [ ] `ORYNX_SECRETS_MASTER_KEY` that decodes to exactly 32 bytes, identically
  provisioned to services that encrypt/decrypt shared secrets.
- [ ] `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` with at least 32 bytes.
- [ ] Explicit HTTPS `ORYNX_CORS_ALLOWED_ORIGINS` and
  `WEBSOCKET_ALLOWED_ORIGINS`, restricted to the approved frontend origin(s).
- [ ] HTTPS `NEXT_PUBLIC_API_BASE_URL` and `NEXT_PUBLIC_WS_BASE_URL`.
- [ ] HTTPS `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` using
  `/api/v1/connectors/oauth/google/callback` and
  `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` using `/integrations`.
- [ ] Register the exact Google callback URI in the Google OAuth client. Provide
  `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` through the secret
  manager.
- [ ] `ORYNX_SECURITY_HSTS_ENABLED=true`.
- [ ] `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` after the initial administrator has
  been provisioned; clear its password secret.
- [ ] PostgreSQL, datasource, Flyway, Redis, Kafka, and observability settings
  point at the staging resources, not local defaults.
- [ ] Provision signing/encryption material using the approved KMS/secret
  manager: RSA-2048+ PKCS#8 private key, stable key ID, 32 random bytes for
  internal-service auth and OAuth state, and a 32-byte AES master key (base64
  form accepted). Mount the private-key file read-only if using the path form;
  limit it to auth-service. Do not print key material to terminal output.
- [ ] Keep provider secrets in the secret manager. Use separate staging
  credentials; do not copy production tokens or user credentials.

First validate the skeleton only; this does not validate deployment readiness:

```powershell
powershell -NoProfile -File .\scripts\ops\validate-env.ps1 -File .env.staging.example -Template -ObservabilityProfile
```

```bash
bash scripts/ops/validate-env.sh --file .env.staging.example --template --profile observability
```

Then run the production validator against the exact operator-supplied file
intended for deployment. If the observability profile is enabled, include
`-ObservabilityProfile` or `--profile observability`. Require
`errors=0 warnings=0`:

```powershell
powershell -NoProfile -File .\scripts\ops\validate-env.ps1 -File .env.staging -Production
```

```bash
bash scripts/ops/validate-env.sh --file .env.staging --production
```

Both validators return nonzero when required configuration is invalid, report
variable names and safe remediation only, and do not modify the supplied file.
Never enable shell tracing or print the environment file. The Bash validator
requires OpenSSL to parse and size-check the PKCS#8 RSA private key; the
PowerShell validator uses Windows CNG. A passing template check is not a
passing staging configuration check.

## 3. Persistent data and migration readiness

- [ ] Confirm PostgreSQL storage is persistent and has adequate capacity.
- [ ] Confirm Redis and Kafka persistence/retention match the staging recovery
  objective. Do not treat ephemeral containers as durable state.
- [ ] Confirm all three Flyway histories and table ownership are understood.
  Keep `SPRING_FLYWAY_ENABLED=true`, Hibernate `ddl-auto=validate`, and schema
  invariant checks enabled.
- [ ] Before the first migration, capture a database backup or provider snapshot.
  For Compose, `scripts/dr/pg-backup.ps1` / `scripts/dr/pg-backup.sh` create a
  custom-format dump, checksum, and manifest.
- [ ] Verify the backup with `scripts/dr/pg-verify.ps1` / `scripts/dr/pg-verify.sh`
  and complete a restore drill into a separate disposable database.
- [ ] Start database dependencies first, then auth/orchestrator, then execution
  and remaining services. Let Flyway and schema verification fail closed;
  investigate migration errors rather than resetting volumes.

## 4. Ingress, health, logging, and monitoring

- [ ] Expose only frontend and gateway routes. Keep service APIs, database,
  Redis, Kafka, and metrics endpoints private.
- [ ] Verify the TLS certificate matches both approved public names and renews
  automatically. Confirm redirects, certificate chain, WebSocket upgrade, and
  callback reachability from the public internet.
- [ ] Wait for all service readiness checks and confirm gateway
  `/actuator/health/readiness` returns success without exposing health details.
- [ ] Check logs for startup/migration errors and verify access tokens, signing
  secrets, webhook bodies, and credentials are not logged.
- [ ] Enable the observability profile with separately managed monitoring
  credentials. Confirm metrics, logs, traces, and alert delivery without
  exposing telemetry endpoints publicly.
- [ ] Record the release image references, configuration version, migration
  versions, backup ID, and validation output.

## 5. Kubernetes staging deployment

- [ ] Install the approved NGINX Ingress Controller, a
  `NetworkPolicy`-enforcing CNI, metrics-server, and the staging telemetry
  collector. Confirm the storage class and registry access.
- [ ] Verify the explicit Kubernetes context's API server against the
  operator-approved staging API server. Pre-create namespace `orynx` with
  label `orynx.io/environment=staging`; the deployment script fails closed
  without that marker.
- [ ] Copy `infra/kubernetes/staging/staging-values.example` to the ignored
  `staging-values.env`. Supply the real hostname, matching HTTPS origin/API/WS
  URLs, exact Google callback (`/api/v1/connectors/oauth/google/callback`),
  frontend redirect (`/integrations`), and immutable `sha256` image references
  for all eight application services. This file must contain no secrets.
- [ ] Build the frontend image with matching
  `NEXT_PUBLIC_API_BASE_URL` and `NEXT_PUBLIC_WS_BASE_URL` build arguments; the
  browser bundle does not adopt these values from a runtime ConfigMap.
- [ ] Provision the required Kubernetes Secrets through the approved secret
  manager. Keep non-secret database/service settings in ConfigMaps. Do not
  apply `15-secrets.template.yaml`; it is excluded from the staging overlay.
- [ ] Provision a hostname-valid TLS certificate in Secret
  `orynx-staging-tls`. Cert-manager manifests are optional and require an
  approved installation, ClusterIssuer permissions, real hostname/contact,
  DNS, and ACME reachability. The included Let's Encrypt staging issuer is not
  browser-trusted.
- [ ] Point the host's A/AAAA or CNAME record to the ingress load balancer.
  Verify DNS, certificate chain/hostname/expiry, HTTPS, frontend/API/WS
  routing, and certificate-renewal monitoring.
- [ ] Register the exact Google callback URL. When provider features are
  enabled, use
  `/api/v1/connectors/ingress/github/<subscriptionKey>` and
  `/api/v1/connectors/ingress/slack/<subscriptionKey>` on the same HTTPS host.
  Restrict CORS and WebSocket origins to the approved frontend origin.
- [ ] Run offline validation first:
  ```powershell
  python .\infra\scripts\validate-kubernetes.py
  python .\infra\scripts\validate-kubernetes.py --staging-values .\infra\kubernetes\staging\staging-values.env --application-env .env.staging
  kubectl kustomize .\infra\kubernetes | Out-Null
  .\scripts\ops\deploy-staging-k8s.ps1 -Target staging
  ```
- [ ] Only after `.env.staging` passes both production validators, Secrets and
  TLS are provisioned, the target context/server and namespace label are
  verified, and explicit approval is granted, run:
  ```powershell
  .\scripts\ops\deploy-staging-k8s.ps1 -Target staging -Apply -ConfirmStaging -Context $env:STAGING_CONTEXT -ExpectedClusterServer $env:STAGING_API_SERVER -Confirm
  ```
  The script checks required Secret keys without printing values, including
  JWT PKCS#8 RSA size, 32-byte AES key, shared-key consistency, rollout,
  Service endpoints, ingress address, public DNS/HTTPS, and callback reachability.
- [ ] Keep the existing single-replica Postgres, Redis, and Kafka workloads
  within approved staging recovery limits. Verify persistent storage, backup,
  restore, migration, monitoring, and alert delivery independently.

## 6. Provider acceptance (separate from local fixtures)

These steps require operator authorization and are not proven by local tests.

### Google

- [ ] Sign into staging as the authorized owner and inspect only the dedicated
  test connection's provider, `ACTIVE` status, expiry, and connection ID. Do not
  display/decrypt tokens or copy credentials into logs or evidence.
- [ ] For expiry coverage, use a dedicated authorized test connection and let
  its access token expire, or use an approved test-only expiry mechanism. Do not
  edit a real user's persisted token record.
- [ ] Make a real read-only Sheets or Drive request that triggers refresh.
  Confirm the operation succeeds, the stored connection remains `ACTIVE`, and
  the expiry/credential update is persisted without exposing token values.
- [ ] Test an invalid/revoked refresh grant only with an explicitly authorized
  disposable test account/connection. Confirm the connection becomes expired
  safely; do not revoke or disconnect an existing user's connection.
- [ ] Temporary provider failure and HTTP 429 behavior are covered by automated
  tests: the connection must remain `ACTIVE` and only sanitized retry/error
  state may be stored. Do not deliberately rate-limit a real account; record
  live transient behavior only if it occurs naturally.
- [ ] For concurrency acceptance, issue two simultaneous operations against
  the dedicated test connection after expiry. Confirm one consistent persisted
  credential set and successful operations; never retrieve token values for
  comparison. Record the before/after status and expiry only.
- [ ] Record provider operation type, connection ID, execution/request
  correlation, and status. Exclude email addresses unless required by the
  authorized test record; never include access or refresh tokens.

### GitHub

- [ ] Create a GitHub connector connection/subscription for a dedicated test
  repository and workflow. Copy its webhook secret and route only into the
  secret manager/configuration UI; never into logs or evidence.
- [ ] Configure the callback as
  `https://<operator-api-host>/api/v1/connectors/ingress/github/<subscriptionKey>`.
- [ ] A repository administrator or GitHub App installation with repository
  webhook-write permission must register it. For a fine-grained token, grant
  repository **Administration: write**; classic tokens require
  `admin:repo_hook`. For a GitHub App, its installation must include the target
  repository and webhook-management permission.
- [ ] Subscribe only to the event needed by the dedicated workflow (supported
  event families: issue opened/closed, pull request opened/closed, push, or
  workflow run completed). Do not change unrelated repository hooks/settings.
- [ ] Trigger one real provider-generated event from the dedicated test
  workflow. Verify GitHub reports a successful delivery and ORYNX records the
  same delivery ID, one durable delivery, and the correlated workflow execution
  ID/history.
- [ ] Redeliver that same GitHub delivery only after checking the original
  delivery record. Confirm it is marked duplicate and creates no second
  execution. A fresh event must use a fresh provider delivery ID.
- [ ] Invalid-signature rejection and duplicate/concurrent delivery behavior
  are automated/local fixture evidence, not live provider acceptance. Do not
  send fabricated invalid requests to the GitHub provider.
- [ ] For a failed callback before durable acceptance, inspect GitHub's failed
  delivery details and retry only after confirming whether ORYNX persisted the
  event. Once accepted, ORYNX dispatch retries transient workflow failures
  internally up to its configured attempt limit; inspect sanitized delivery
  status and execution history before requesting provider redelivery.
- [ ] Preserve evidence: repository/workflow identity, event type, provider
  delivery ID, HTTP result, ORYNX delivery ID/status, execution correlation,
  duplicate result, and relevant failure/retry state. Exclude signatures and
  webhook secrets.

### Slack

- [ ] An authorized Slack workspace admin must install/configure the ORYNX app
  in the named workspace and designate a private or public dedicated test
  channel. This requires actual ORYNX app/workspace authorization; a separate
  Copilot Slack connector connection does not establish it.
- [ ] Create the ORYNX Slack connector subscription and configure
  `https://<operator-api-host>/api/v1/connectors/ingress/slack/<subscriptionKey>`
  as the Events API or slash-command request URL.
- [ ] Configure the connector with the app's Slack signing secret and bot token
  as connector credentials, never in the deployment report.
- [ ] Choose one supported path: for public-channel message events, subscribe
  to `message.channels`, grant the bot `channels:history`, and invite the app
  to the dedicated test channel; for slash commands, configure the selected
  command and grant `commands`. Set the subscription event type to
  `slack.message.received` or `slack.command.received` respectively.
- [ ] Complete Slack Events API URL verification if using events, then deliver
  one actual Slack-generated message/command from the designated test channel.
  Verify valid HMAC signature and timestamp within the 300-second replay window,
  durable delivery, event/trigger ID, and correlated workflow execution.
- [ ] Redeliver the same provider event only if Slack supports the retry for
  that request; confirm the same event/trigger ID is deduplicated and does not
  create a second execution. Invalid signature and stale timestamp rejection
  are automated/local fixture evidence, not live acceptance.
- [ ] Disconnect and reconnect only the dedicated test connector. Confirm the
  connection status recovers and no credential appears in API output/logs.
- [ ] Record workspace/app identity, event or command type, Slack event/trigger
  ID, delivery and execution correlation, duplicate result, and disconnect /
  reconnect status. Do not send unsolicited messages or include tokens,
  signing secrets, or message content unrelated to the test.

## 7. Rollback and stop conditions

- [ ] Keep the prior immutable image set available and record its digest/tag.
- [ ] If readiness or smoke checks fail, remove staging ingress traffic and roll
  back application images/configuration to the recorded compatible release.
- [ ] Treat database migrations as forward-only unless a migration explicitly
  documents a safe reverse. Do not automatically restore over the active
  database. Validate recovery on an isolated database first and require
  operator approval before any destructive restore.
- [ ] Never use `docker compose down -v` on staging data. A normal `docker
  compose down` preserves named volumes.
- [ ] Stop the rollout on failed validator checks, unhealthy readiness, failed
  backup verification, schema invariant failure, missing TLS, or unverified
  secret injection.

## 8. Release sign-off

- [ ] Production-mode validator reports zero errors and zero warnings.
- [ ] All required services are healthy and readiness probes pass.
- [ ] Migration, backup verification, smoke, and rollback checks are recorded.
- [ ] Provider results are classified separately as automated, local runtime,
  live provider, externally blocked, or not tested. Never treat fixtures as
  live provider acceptance.
- [ ] An authorized operator explicitly approves the staging deployment.
