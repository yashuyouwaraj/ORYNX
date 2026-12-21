# ORYNX Final Release Closure Report

## Executive Verdict

**PARTIALLY_COMPLETE**

Local configuration hardening and regression coverage are implemented, but the
available local `.env` fails the production gate and no actual `.env.staging`
was supplied. Staging validation is `NOT_TESTED`; authorized live
Google-refresh, GitHub-webhook, and Slack-event acceptance has not been
completed. Do not deploy staging until the environment gate passes and an
authorized operator approves the deployment.

## Kubernetes Staging Infrastructure Implementation

**Overall: `PARTIALLY_COMPLETE`** — the staging Kubernetes configuration and
validation-only deployment workflow are implemented and locally testable.
Staging is not ready to deploy because no real `.env.staging`, operator host,
TLS material, Kubernetes context, or authorized staging infrastructure was
available.

| Gate | Status and evidence |
|---|---|
| Ingress, routing, and TLS references | `IMPLEMENTED` — `orynx.local` was replaced by a required hostname sentinel rendered only by the staging overlay. HTTPS redirects to `orynx-staging-tls`; `/` routes to frontend and `/api` plus `/ws` route to gateway. OAuth paths remain exact. |
| Secret and environment configuration | `IMPLEMENTED` — non-secret database/endpoints use ConfigMaps; the default overlay excludes the placeholder Secret template. Deployment preflight checks required Secret keys, shared token/key consistency, 32-byte AES material, and PKCS#8 RSA-2048+ JWT material without printing values. |
| Health and reliability | `IMPLEMENTED` — verified application probes retained; startup probes added for frontend/Postgres/Redis/Kafka. Pod service-account token automount is disabled, resource limits and rolling strategies are retained, and gateway has a one-available-replica PDB. |
| Deployment automation | `IMPLEMENTED` — `scripts/ops/deploy-staging-k8s.ps1` defaults to offline validation; cluster writes require explicit staging target, context/server match, labeled namespace, production `.env.staging` validators, Secrets/TLS, and explicit confirmation. |
| Local Kubernetes validation | `LOCAL_VALIDATION_PASSED` — `infra/scripts/validate-kubernetes.py` and focused endpoint/image-reference tests passed (see current run evidence below). Kustomize output was rendered locally with disposable test values only. |
| Kubernetes cluster access | `NOT_TESTED` — no kubectl context was configured; no cluster was contacted or changed. |
| DNS, TLS endpoint, OAuth callback, services, and monitoring | `NOT_TESTED` — no operator domain, certificate, cluster, or external endpoint was available. |
| Staging configuration | `BLOCKED_EXTERNAL_DEPENDENCY` — `.env.staging` is absent; the tracked templates are not deployment configuration. |

### 2026-12-22 Kubernetes implementation verification

- Offline manifest validation: `LOCAL_VALIDATION_PASSED` —
  `python -B infra\scripts\validate-kubernetes.py` validated **62 resources**:
  11 workloads, 11 Services, 10 ConfigMaps, 7 Secret templates, 6 HPAs,
  1 Ingress, 1 PDB, and 14 NetworkPolicies.
- Focused validator tests: `AUTOMATED_TEST_VERIFIED` — **8/8 passed**.
- Disposable Kustomize render: `LOCAL_VALIDATION_PASSED` — operator-shaped test
  values rendered 8 immutable application image digests, the configured ingress
  host and TLS Secret reference, and no placeholder, development hostname, or
  Secret resource. The synthetic values file was removed after the check.
- Deployment workflow: `LOCAL_VALIDATION_PASSED` — validation-only invocation
  passed both with operator values absent and with disposable test values. It
  did not contact a Kubernetes context or change a cluster.
- `git diff --check`: passed; Git emitted only existing LF/CRLF normalization
  notices.
- Actual `.env.staging` and `staging-values.env` remain absent. DNS, certificate
  validity, cluster state, external endpoints, database migrations, monitoring,
  backup, and rollback remain `NOT_TESTED`; no live staging readiness is claimed.

Operator inputs still required: a public staging hostname and matching HTTPS
origins/callback URLs; immutable SHA-256 image references for all eight
application services; frontend image built with matching API/WebSocket build
arguments; validated `.env.staging`; namespaced Secrets from the approved
secret manager; trusted TLS Secret or approved cert-manager setup; staging
cluster context/API server, pre-labeled namespace, ingress controller,
NetworkPolicy CNI, storage, and monitoring. The cert-manager examples are
optional and target ACME staging, which is not browser-trusted.

No cluster, DNS, TLS endpoint, database, Redis, Kafka, provider, or monitoring
system was accessed. No deployment, database migration/reset, PVC deletion,
provider mutation, credential revocation, commit, or push occurred. Existing
single-replica data services remain foundation workloads; validate recovery
and availability requirements before use.

Next operator actions:

1. Copy `infra/kubernetes/staging/staging-values.example` to the ignored
   `staging-values.env`, supply only approved public endpoint values and
   immutable application image digests, and validate/render the overlay.
2. Populate `.env.staging` from the approved secret manager and require both
   production validators to report `errors=0 warnings=0`.
3. Provision TLS and Kubernetes Secrets; verify the intended cluster server,
   namespace staging label, DNS, ingress controller, and storage.
4. Run `.\scripts\ops\deploy-staging-k8s.ps1 -Target staging` first. Only after
   explicit deployment approval use `-Apply -ConfirmStaging -Context
   $env:STAGING_CONTEXT -ExpectedClusterServer $env:STAGING_API_SERVER -Confirm`.

## 2026-12-21 Final Staging Gate & Availability Check

### Actual staging configuration

- `.env.staging` is absent. In this gate check, no production-mode validation
  was run against the local `.env` or the placeholder template. Actual staging
  validation is `NOT_TESTED`; no staging values were invented, copied from
  development, or written to disk.
- Operator inputs must be supplied using `.env.staging.example`:
  - Database: `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`,
    `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD`; plus the
    staging database endpoint/configuration for the selected platform.
  - Provider/runtime: `NVIDIA_API_KEY`, `GOOGLE_OAUTH_CLIENT_ID`, and
    `GOOGLE_OAUTH_CLIENT_SECRET` as required by the current production gate.
  - Signing/encryption: one persistent RSA-2048+ PKCS#8 JWT key (PEM or
    read-only mounted path), stable `ORYNX_AUTH_JWT_ACTIVE_KEY_ID`,
    `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false`, both legacy HS256 flags
    false, random 32+ byte `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` and OAuth state
    secret, and a 32-byte `ORYNX_SECRETS_MASTER_KEY` shared consistently by
    consumers.
  - Operator-owned endpoints: approved HTTPS-only
    `ORYNX_CORS_ALLOWED_ORIGINS`, `WEBSOCKET_ALLOWED_ORIGINS`,
    `NEXT_PUBLIC_API_BASE_URL`, `NEXT_PUBLIC_WS_BASE_URL`, Google callback
    `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` ending in
    `/api/v1/connectors/oauth/google/callback`, and
    `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` ending in `/integrations`.
  - Security/schema: `ORYNX_SECURITY_HSTS_ENABLED=true`,
    `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` after provisioning, and staging Flyway,
    Hibernate validation, schema checks, Redis/Kafka and service-discovery
    settings. Optional separate migration-role variables are
    `SPRING_FLYWAY_USER`/`SPRING_FLYWAY_PASSWORD`; supply
    `GRAFANA_ADMIN_PASSWORD` and `POSTGRES_MONITOR_PASSWORD` only when the
    observability profile is enabled.
- The final gate requires both production validators to run against that same
  operator-supplied file and each report `errors=0 warnings=0`. This has not
  occurred.

### Infrastructure verification

| Check | Evidence and status |
|---|---|
| Local runtime | **`LOCAL_RUNTIME_VERIFIED`** — Docker Compose showed 11/11 services healthy in this check. |
| Staging DNS, HTTPS, TLS, callback reachability, API/WS endpoints | **`NOT_TESTED`** — no staging hostnames, certificate, or staging file were supplied. |
| Staging database, migration readiness, Redis, Kafka | **`NOT_TESTED`** — local container health does not prove staging connectivity, migrations, or persistence. |
| Staging readiness endpoints | **`NOT_TESTED`** — no staging endpoint was available; Docker health is not an HTTP readiness probe. |
| Monitoring and alert delivery | **`NOT_TESTED`** — no staging monitoring account/configuration or alert destination was provided. |
| Staging backup, restore, rollback | **`NOT_TESTED`** — procedures are documented, but no staging backup or restore/rollback drill was run. |

At this gate, the Kubernetes ingress still used `orynx.local` without TLS.
The later infrastructure implementation replaces it with a required hostname
placeholder and TLS Secret reference, but this configuration-only change does
not verify a real staging DNS name, certificate, or cluster.

### Live provider availability

- Google lifecycle: `NOT_TESTED`. No authorized dedicated staging test
  connection was confirmed, so no refresh, provider operation, credential
  persistence check, invalid-grant test, 429 test, or concurrent refresh was
  attempted. The previous Google Sheets/Drive live-operation evidence remains
  historical and does not establish refresh acceptance.
- GitHub webhook: `BLOCKED_EXTERNAL_DEPENDENCY`. No explicit webhook-mutation
  approval was provided, and the exposed GitHub tools did not provide webhook
  registration or webhook-write permission inspection. No registration or
  event delivery was attempted. Required operator input: explicit approval and
  a repository administrator or authorized GitHub App installation with
  webhook-write permission, public HTTPS callback, and dedicated test
  repository/workflow.
- Slack event: `BLOCKED_EXTERNAL_DEPENDENCY`. The Copilot Slack connector
  reports `not_connected`; this does not establish ORYNX app installation or
  workspace authorization. No authorized ORYNX workspace, app scopes, signing
  secret, or designated test channel was confirmed, and no event was sent.

### Regression and release decision

- No application or configuration implementation changed in this gate check;
  the preceding verified results remain: Bash and PowerShell validators
  **17/17 each**, orchestrator targeted tests **15 passed**, execution targeted
  tests **17 passed**, frontend **226 passed** with lint/typecheck passing, and
  `git diff --check` passing. These suites were not rerun in this check.
- No `.env` modification, external provider mutation, credential revocation,
  database reset, Docker volume deletion, deployment, commit, or push occurred.
- **Verdict: `PARTIALLY_COMPLETE`; not ready for staging deployment.** The
  local runtime is healthy, but there is no real staging configuration or
  staging infrastructure evidence, and Google/GitHub/Slack live acceptance
  remains incomplete or externally blocked. Proceed only after the actual
  staging validator gate, infrastructure checks, provider acceptance plan,
  backup/rollback checks, and explicit deployment approval are complete.

## Current Staging Validation & Acceptance Preparation

### Configuration workflow and validation

- Added the secret-free `.env.staging.example` variable inventory and exempted
  only that template from the `.env.*` ignore rule; operator `.env.staging`
  files remain ignored.
- Bash and PowerShell validators now give safe remediation pointers, validate
  a stable JWT key ID, reject placeholder AES material and weak/malformed
  signing keys, and require matching production checks for legacy JWT, HTTPS
  origins, exact OAuth paths, HSTS, and bootstrap state.
- Bash validator regressions: **17/17 passed**. PowerShell validator
  regressions: **17/17 passed**. Coverage includes explicit production-file
  input, valid/malformed/weak RSA PKCS#8 keys, missing required values,
  ephemeral signing, placeholders in required and optional settings, insecure
  URLs, incorrect OAuth paths, safe output, and input-file immutability.
- `.env.example` and `.env.staging.example` template/observability checks:
  **0 errors, 0 warnings** in Bash. PowerShell staging-template/observability
  check: **0 errors, 0 warnings**. Both validators reject the staging template
  in production mode; template-mode success is not staging acceptance.
- The actual local `.env` production-mode validation reported **11 errors,
  0 warnings** in both validators. The file was hash-verified unchanged. These
  are local configuration failures, not a staging configuration result.
- No `.env.staging` file was present. Actual staging validation is
  `NOT_TESTED`; do not infer staging readiness from the template.

### Fresh regression and runtime evidence

- Orchestrator connector/OAuth/ownership/webhook selectors:
  **15 passed, 0 failed, 0 errors, 0 skipped**. This includes Google refresh
  and invalid-grant/429 handling, reconnect preservation, Slack signature and
  replay fixtures, PostgreSQL connector ownership/encryption, and GitHub
  signature/deduplication/workflow-correlation coverage.
- Execution DAG, handlers, and workflow execution engine selectors:
  **17 passed, 0 failed, 0 errors, 0 skipped**.
- Frontend tests: **226 passed, 0 failed, 0 skipped**. Frontend lint and
  typecheck exited successfully.
- Docker Compose: **11/11 services healthy** after the regression runs.
- `git diff --check`: passed. Git emitted existing LF/CRLF normalization
  notices; no whitespace errors remained.
- No backend implementation or frontend source changes were made in this
  continuation. The backend verification was targeted to connector/OAuth and
  execution behavior; the full backend suite was not rerun.

### Provider and security evidence

- Google Sheets and Drive operations already completed in the 2026-12-20 pass
  remain `LIVE_PROVIDER_VERIFIED`. This continuation did not inspect a live
  connection or perform a token refresh. Live expiry/forced refresh,
  post-refresh operation, concurrent refresh, and persisted status remain
  `NOT_TESTED`. Automated refresh, revoked-grant, and transient HTTP 429
  behavior are `AUTOMATED_TEST_VERIFIED`. The implementation uses
  transactional row locking; no dedicated concurrent-refresh database test
  was run.
- GitHub provider-generated webhook acceptance remains
  `BLOCKED_EXTERNAL_DEPENDENCY`. No webhook was registered or modified and no
  provider event was delivered. Automated PostgreSQL tests cover signed
  ingress, signature rejection/rotation, duplicate/concurrent delivery, and
  execution correlation. Operator action: provide explicit approval plus a
  repository administrator or installed GitHub App with webhook-write access,
  a public HTTPS callback, and a dedicated test workflow.
- Slack provider-generated event acceptance remains
  `BLOCKED_EXTERNAL_DEPENDENCY`. No authorized workspace or designated test
  channel was available and no live event was sent. Automated fixtures cover
  signature validation, timestamp replay rejection, URL verification, and
  slash-command normalization; Slack-specific PostgreSQL deduplication and
  execution correlation were not separately exercised.
- Connector ownership, credential encryption/response omission, OAuth state
  tampering/expiry, GitHub/Slack signature validation, webhook idempotency,
  and execution correlation were verified by the targeted automated suites.
  Gmail sending remains `DEFERRED`.
- The validators check HTTPS URL syntax and configured paths, but do not prove
  domain ownership, DNS resolution, certificate validity, or TLS reachability.
  They also cannot establish the randomness/rotation policy of operator-supplied
  secrets; secret-manager provisioning and ingress checks remain operator
  gates.
- A dedicated concurrent Google-refresh database test and Slack-specific
  PostgreSQL deduplication/correlation test were not run. The available Google
  row-lock implementation and shared connector/GitHub delivery tests do not
  replace those acceptance checks.
- No provider resources were mutated, no user credentials revoked, no
  deployment performed, and no database or Docker volumes reset.

### Current continuation files

- `.env.staging.example`, `.gitignore`, `.github/workflows/ci.yml`
- `scripts/ops/validate-env.ps1`, `scripts/ops/validate-env.sh`
- `scripts/ops/tests/validate-env.Tests.ps1`,
  `scripts/ops/tests/validate-env.test.sh`
- `docs/ENVIRONMENT_SETUP.md`, `docs/README.md`,
  `docs/ORYNX_GOOGLE_OAUTH_CONFIGURATION.md`,
  `docs/runbooks/STAGING_DEPLOYMENT_CHECKLIST.md`,
  `docs/ORYNX_FINAL_RELEASE_CLOSURE_REPORT.md`

### Next actions

1. Supply operator-approved staging domains, TLS, database/provider settings,
   and persistent signing/encryption material through the secret manager.
2. Copy the template to `.env.staging`, populate real values without modifying
   `.env`, then run both production validators against that exact file until
   they report `errors=0 warnings=0`.
3. Use an authorized dedicated Google test connection to execute the documented
   refresh lifecycle; do not revoke or disconnect an existing user's connection.
4. Authorize GitHub webhook-write access and a dedicated test workflow, and
   provide a Slack workspace admin plus a dedicated channel before live
   provider acceptance.
5. Complete backup/restore, migration, health, monitoring, and rollback checks.
   Obtain explicit staging deployment approval only after those gates pass.

## 2026-12-21 Fresh Closure Reconciliation

### Changes and local verification

- Production validators now independently enforce a persistent RS256 key,
  disabled ephemeral signing and admin bootstrap, strong shared secrets,
  valid PKCS#8 RSA private-key material (at least 2048 bits), 256-bit AES key
  material, explicit HTTPS public-DNS CORS/WebSocket origins and frontend API
  URLs, exact HTTPS Google callback/redirect paths, and HSTS. Development and
  template modes remain supported.
- Bash validator regressions: **8/8 passed**. PowerShell validator regressions:
  **8/8 passed**, including valid key parsing, malformed-key rejection, and a
  missing/unreadable JWT key path. Both
  `.env.example` template/observability checks reported `errors=0 warnings=0`.
- Production validation against the actual `.env`: **10 errors, 0 warnings**
  from both Bash and PowerShell. No environment values were printed.
  Failures require operator configuration for:
  - `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false`
  - `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` or a readable
    `ORYNX_AUTH_JWT_PRIVATE_KEY_PATH`
  - Explicit HTTPS public-DNS values for `ORYNX_CORS_ALLOWED_ORIGINS`,
    `WEBSOCKET_ALLOWED_ORIGINS`, `NEXT_PUBLIC_API_BASE_URL`, and
    `NEXT_PUBLIC_WS_BASE_URL`
  - HTTPS Google callback at
    `/api/v1/connectors/oauth/google/callback`
  - HTTPS OAuth frontend redirect at `/integrations`
  - `ORYNX_SECURITY_HSTS_ENABLED=true`
  - `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` after administrator provisioning
- Orchestrator connector/OAuth/ownership/webhook/dispatch selectors:
  **87 passed, 0 failed, 0 errors, 0 skipped**.
- Execution handlers, DAG, request consumer, and execution engine selectors:
  **21 passed, 0 failed, 0 errors, 0 skipped**.
- Frontend tests: **226 passed, 0 failed, 0 skipped**. Frontend lint and
  typecheck both exited successfully.
- Docker Compose: **11/11 services healthy** (auth, execution, frontend,
  gateway, Kafka, memory, orchestrator, planning, PostgreSQL, realtime, Redis).
- `git diff --check`: passed; Git reported existing LF/CRLF normalization
  notices only.

### Evidence classifications

- Production validator hardening and staging handoff: `IMPLEMENTED`.
- Validator regression tests and the backend/frontend suites above:
  `AUTOMATED_TEST_VERIFIED`.
- Current Docker health: `LOCAL_RUNTIME_VERIFIED`.
- Google Sheets and Drive operations already completed in the 2026-12-20
  acceptance pass remain `LIVE_PROVIDER_VERIFIED`; this continuation did not
  repeat those operations.
- Google token expiry/forced refresh, post-refresh provider operation, and
  persisted status in this continuation: `NOT_TESTED`. The integrations page
  redirected to login, and the available database client returned
  “Connection not found”; no authenticated connection record was inspected.
  Automated refresh success, revoked-token handling, and transient HTTP 429
  handling remain `AUTOMATED_TEST_VERIFIED`.
- GitHub provider-generated webhook acceptance:
  `BLOCKED_EXTERNAL_DEPENDENCY`. Read-only workflow listing for
  `yashuyouwaraj/ORYNX` succeeded, but webhook registration/event delivery was
  not available in the exposed tools, so webhook-write permission was not
  established. A repository administrator or installed GitHub App with
  repository webhook-write access must register the public HTTPS ingress URL
  for a dedicated workflow.
- Slack provider-generated event acceptance:
  `BLOCKED_EXTERNAL_DEPENDENCY`. No authorized ORYNX workspace or test
  destination was available; the Copilot Slack connector reported
  `not_connected`.
- No provider settings were mutated, no real credentials were revoked, and no
  staging deployment, database reset, or Docker volume deletion occurred.

### Security and traceability verification

- Connector ownership is scoped by `userId`; automated PostgreSQL tests cover
  cross-owner access rejection. Connector secrets use AES-256-GCM with random
  96-bit IVs; tests confirm credentials are encrypted at rest and omitted from
  API responses.
- Google OAuth state is HMAC-signed and compared in constant time; automated
  coverage rejects tampered/expired state. GitHub and Slack webhook handlers
  use HMAC signatures with constant-time comparison; Slack enforces a
  timestamp replay window.
- Automated connector integration tests verify GitHub signature rejection,
  signing-secret rotation, duplicate/concurrent delivery handling, and
  execution correlation. Workflow dispatch tests cover idempotency/reliability.
- Google refresh tests verify successful credential persistence, expiry only
  for invalid/revoked grants, and preservation of `ACTIVE` status for transient
  HTTP 429 failures. These are implementation/test findings, not provider-live
  evidence.
- Google OAuth HTTP calls configure a 10-second connect timeout and 10/15-second
  request timeouts. A comprehensive timeout matrix across all connector
  providers was not exercised in this pass.
- Gmail sending remains `DEFERRED`; the supported Gmail connector is read-only
  polling, and no outbound email was sent.

### Staging handoff and changed files

- Added [STAGING_DEPLOYMENT_CHECKLIST.md](./runbooks/STAGING_DEPLOYMENT_CHECKLIST.md)
  covering operator-provided HTTPS/DNS/TLS, secret management, migration
  readiness, health/monitoring, backup/restore, rollback, and provider
  acceptance. The current Kubernetes ingress still uses `orynx.local` without
  TLS; the checklist requires operator-supplied values before deployment.
- This continuation changed exactly:
  `.env.example`, `.github/workflows/ci.yml`,
  `docs/ORYNX_FINAL_RELEASE_CLOSURE_REPORT.md`, `docs/README.md`,
  `docs/runbooks/STAGING_DEPLOYMENT_CHECKLIST.md`,
  `scripts/ops/validate-env.ps1`, `scripts/ops/validate-env.sh`,
  `scripts/ops/tests/validate-env.Tests.ps1`, and
  `scripts/ops/tests/validate-env.test.sh`.
- The existing dirty worktree was preserved; no unrelated user changes were
  reverted. The actual `.env` was not edited. No production domains,
  certificates, credentials, or secrets were invented or added.

### Remaining operator actions

1. Provide approved staging frontend/API DNS names and TLS; configure the
   deployment secret manager with a persistent RS256 key and the required
   application/database/provider settings. Do not put secret values in Git.
2. Provision the initial administrator, then set
   `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` and remove its bootstrap password.
3. Configure the explicit HTTPS CORS/WebSocket origins, frontend API URLs, and
   exact Google callback/redirect paths listed above; run both production
   validators against the deployment configuration until each reports
   `errors=0 warnings=0`.
4. For Google lifecycle acceptance, provide an authenticated staging ORYNX
   session and an explicitly authorized dedicated test connection. Do not
   revoke a real user's credentials.
5. For GitHub acceptance, authorize repository/App webhook-write access
   (fine-grained token: repository **Administration: write**; classic token:
   `admin:repo_hook`) and a dedicated test workflow.
6. For Slack acceptance, provide an authorized workspace admin, install/configure
   the ORYNX app with the required event/command scope, and name a dedicated
   test channel.
7. Record migration/backup/restore and rollback evidence, then separately
   approve a controlled staging deployment.

## 2026-12-20 Reconciliation

### Repository and verification state

- Git state: clean `main` worktree before changes.
- Docker services: no local Compose stack was running during this reconciliation.
- The reconnect callback had a credential-preservation gap: if Google omitted `refresh_token` during reconnect, the existing refresh token could be replaced by an incomplete credential set.
- `ConnectorService.completeGoogleOAuthCallback(...)` now preserves an existing refresh token when reconnecting the same Google account and provider.
- Added `ConnectorOAuthReconnectTest` for the reconnect credential-preservation path.

### Newly executed evidence

- Frontend: `226/226` tests passed; `npm run typecheck` passed.
- Orchestrator focused tests: `15/15` passed:
  - `ConnectorOAuthReconnectTest`: `1/1`
  - `GoogleOAuthServiceTest`: `3/3`
  - `ConnectorProvidersUnitTest`: `6/6`
  - `WorkflowTriggerFacadeControllerTest`: `2/2`
  - `WorkflowTriggerFacadeServiceTest`: `3/3`
- Execution phase-node tests: `13/13` passed:
  - `Phase3TaskHandlersTest`: `9/9`
  - `DagDataflowAndBranchingTest`: `4/4`
- Frontend lint: **PASS**. Final lint reports `0` errors and `0` warnings.

External provider acceptance remains unchanged:

- Google live Sheets and Drive connect/operate/disconnect/reconnect: **LIVE_PROVIDER_VERIFIED** in the 2026-12-20 closure pass.
- Google refresh and revoked-token behavior: **NOT TESTED** live.
- Gmail send: **NOT TESTED** and requires explicit approval.
- GitHub live account event delivery: **BLOCKED** / no authorized live webhook configuration.
- Slack live workspace: **BLOCKED**; no workspace or test destination authorized.

## 2026-12-20 External Acceptance Closure

### Final local runtime and implementation status

- Docker Compose local environment: **LOCAL_RUNTIME_VERIFIED**
  - 10/10 active containers reported healthy: auth, orchestrator, execution, gateway, frontend, planning, memory, realtime, PostgreSQL, Redis, and Kafka.
- Google OAuth implementation: **AUTOMATED_TEST_VERIFIED**
  - The reconnect callback preserves an existing refresh token when Google omits a replacement refresh token.
  - OAuth state, least-privilege scopes, token refresh, revocation, and credential encryption are implemented.
- Google live consent/connect/disconnect/reconnect: **LIVE_PROVIDER_VERIFIED**
  - Sheets callback persisted ACTIVE connection ID `2`, then reconnect produced ACTIVE ID `4`.
  - Drive callback persisted ACTIVE connection ID `3`, then reconnect produced ACTIVE ID `5`.
  - Real provider operations completed for Sheets create/write/read/update and Drive create/metadata/content.
- GitHub live webhook delivery: **BLOCKED_EXTERNAL_DEPENDENCY**
  - Signed ingress, event normalization, deduplication, and workflow dispatch are **AUTOMATED_TEST_VERIFIED**.
  - No GitHub webhook secret or authorized repository/webhook configuration was available in this environment.
  - Live provider-generated event acceptance remains unverified.
- Slack live event or command: **BLOCKED_EXTERNAL_DEPENDENCY**
  - Slack signing-secret and bot-token variables were absent.
  - No Slack workspace or test destination was available.
- Gmail: **IMPLEMENTED** read-only polling and filtering; **NOT_TESTED** live sending.
  - `GmailConnectorHandler` contains read-only message listing and polling operations only.
  - Gmail sending, replies, and inbox modification are **DEFERRED** until explicit user authorization and a controlled test destination.
- Frontend lint: **PASS**
  - Final lint: `0` errors, `0` warnings.
- Frontend typecheck: **PASS**
  - `npm run typecheck` completed successfully.
- Frontend tests: **226/226 passed**.
- Production readiness: **NOT READY**
  - Production environment validation reported 3 errors: ephemeral dev JWT key enabled, localhost/loopback CORS origins, and a non-HTTPS Google OAuth callback.

### Fresh regression evidence

| Suite | Result |
|---|---|
| Frontend `npm test` | 226 passed, 0 failed |
| Frontend `npm run typecheck` | PASS |
| Frontend `npm run lint` | 0 errors, 0 warnings |
| Orchestrator OAuth/reconnect/connector/trigger/webhook/authorization selectors | 43 passed, 0 failed |
| Execution DAG dataflow and Phase 3 handler selectors | 13 passed, 0 failed |
| Production environment validation | FAIL: 3 errors, 2 warnings |

### Browser and consent handoff

- An earlier shared-browser check found neither `orynx_token` nor `token` and the page remained unauthenticated.
- A later user sign-in established an authenticated ORYNX session and `/integrations` became visible.
- Google Sheets OAuth consent was initiated only after the authenticated session was established.

### 2026-12-20 Live UI execution result

- ORYNX login was established and `/integrations` became visible.
- Google Sheets callback persisted ACTIVE connection ID `2`; real create/write/read/update operations passed.
- Sheets disconnect removed ID `2`; reconnect persisted ACTIVE ID `4`; post-reconnect read passed.
- Google Drive callback persisted ACTIVE connection ID `3`; real create/metadata/content operations passed.
- Drive disconnect removed ID `3`; reconnect persisted ACTIVE ID `5`; post-reconnect content read passed.
- Refresh timing and revoked-token revocation remain `NOT_TESTED` live.
- GitHub live webhook delivery remains blocked by unavailable authorized repository/webhook setup.
- Slack live acceptance remains blocked by unavailable workspace credentials/test destination.
- Production deployment remains blocked by the 3 production configuration errors and staging/TLS/domain approval.

### Exact remaining external actions

1. Supply a valid ORYNX operator account and authorize fresh Google OAuth consent for Sheets, Drive, and read-only Gmail in the real UI.
2. Configure an authorized GitHub repository/App webhook and deliver a real issue, pull-request, push, or workflow-run event.
3. Supply a Slack workspace/signing secret/test channel and authorize one incoming message or slash-command event.
4. Explicitly authorize Gmail sending and provide a controlled test destination before implementing or testing send operations.

### 2026-12-20 Google OAuth live closure

#### Google Sheets

- **Status:** `LIVE_PROVIDER_VERIFIED`
- Google account: `amanyouwaraj@gmail.com`
- Initial callback connection: ID `2`, `ACTIVE`
- Initial acceptance spreadsheet: `ORYNX-Google-Sheets-Acceptance-1797784807283`
- Spreadsheet ID: `1uq3a8RLgy1yii_-W7UM6ztLHrX2gFD1rDXUyXawXPTo`
- Worksheet: `AcceptanceTest`, sheet ID `1655198368`
- Workflow `1`, execution `1`: spreadsheet creation completed
- Workflow `2`, execution `1`: write/read/update/read completed
  - Write: 2 rows, 3 columns, 6 cells
  - Initial read: `INITIAL`
  - Update: `AcceptanceTest!C2` changed to `UPDATED`
  - Final read confirmed `UPDATED`
- Disconnect lifecycle: UI disconnect returned `Connection disconnected and subscriptions removed`; Sheets connection ID `2` was removed
- Reconnect callback: connection ID `4`, `ACTIVE`, account `amanyouwaraj@gmail.com`
- Workflow `5`, execution `1`: post-reconnect read completed and returned `UPDATED`

#### Google Drive

- **Status:** `LIVE_PROVIDER_VERIFIED`
- Google account: `amanyouwaraj@gmail.com`
- Initial callback connection: ID `3`, `ACTIVE`
- Acceptance file: `ORYNX-Drive-Acceptance-1797784905384.txt`
- File ID: `1RfatSPDB5lUOOxPMFdRSBk-0enxDdEsz`
- Workflow `3`, execution `1`: file creation completed
- Workflow `4`, execution `1`: metadata and content reads completed
  - MIME: `text/plain`
  - Size: `61`
  - Content: `ORYNX Drive live acceptance: create/metadata/content verified`
- Disconnect lifecycle: UI disconnect returned `Connection disconnected and subscriptions removed`; Drive connection ID `3` was removed
- Reconnect callback: connection ID `5`, `ACTIVE`, account `amanyouwaraj@gmail.com`
- Workflow `6`, execution `1`: post-reconnect content read completed with the same verified content

#### Token lifecycle

- **Refresh behavior:** `NOT_TESTED` live after this pass. Automated refresh success, invalid/revoked refresh, and transient rate-limit handling were verified.
- **Refresh-token preservation:** `IMPLEMENTED` and `AUTOMATED_TEST_VERIFIED`; the live disconnect removed the connection, so the reconnect used the fresh Google consent refresh token rather than a deleted stored record.
- **Revoked-token handling:** `NOT_TESTED` live. No real user token was revoked outside the authorized UI disconnect lifecycle.
- **Concurrent refresh protection:** `IMPLEMENTED` using PostgreSQL pessimistic row locking and re-reading the locked connection before refresh.
- **Refresh failure behavior:** Invalid or revoked tokens mark the connection `EXPIRED`; HTTP 429 and transient provider failures retain `ACTIVE` and record a sanitized temporary refresh error.

#### Fresh 2026-12-20 engineering closure

- Added pessimistic lock lookup in `ConnectorConnectionRepository`.
- Updated `GoogleOAuthService.getValidAccessToken(...)` to re-fetch and lock persisted connections before refresh.
- Updated refresh failure classification to avoid marking rate-limited or transient failures as permanently expired.
- Removed the duplicate `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED` entry from local `.env`.
- Added refresh success, invalid-refresh, and temporary 429 regression coverage.

#### Remaining provider and deployment blockers

- GitHub live webhook delivery: `BLOCKED_EXTERNAL_DEPENDENCY`; GitHub account access can list `yashuyouwaraj/ORYNX` with admin permissions, but no provider webhook mutation capability is available in this tool session and no user-authorized webhook registration is confirmed.
- Slack live event delivery: `BLOCKED_EXTERNAL_DEPENDENCY`; Slack signing-secret and bot-token variables are configured, but workspace identity and a test destination are unavailable.
- Gmail sending: `DEFERRED` until explicit authorization
- Production environment validation: `NOT READY`; 3 errors and 2 warnings remain
5. Replace loopback CORS and Google callback settings with an HTTPS staging domain.
6. Disable the ephemeral JWT dev key and provide production signing, encryption, database, Redis, Kafka, OAuth, TLS, and callback configuration.

## Starting Baseline

The closure started from the previous `NOT READY — RELEASE BLOCKERS REMAIN` baseline:

- Frontend auth hydration fix was present.
- Frontend auth regression test was present.
- Frontend 226-test suite and typecheck evidence existed.
- 16 SSRF/HTTP tests and 28 webhook/OAuth/authorization tests passed.
- A disposable PostgreSQL backup and restore passed.
- The isolated release verifier passed.
- Google OAuth reached the Google sign-in page.

## Changes Implemented

- Added shared gateway security headers:
  - `X-Content-Type-Options`
  - `X-Frame-Options`
  - `Referrer-Policy`
  - `Permissions-Policy`
  - `Cross-Origin-Opener-Policy`
  - `Cross-Origin-Resource-Policy`
  - Optional HSTS in production mode.
- Added matching frontend security headers.
- Added production validation to PowerShell and Bash environment validators.
- Added production checks for:
  - Ephemeral JWT keys
  - RS256 private key configuration
  - Secrets master key
  - OAuth state secret
  - Legacy HS256 mode
  - Explicit CORS origins
  - HTTPS Google OAuth callback
  - Admin bootstrap disablement
- Added gateway security-header regression coverage.
- Added write-capable Google Sheets and Google Drive connector operations and a `GOOGLE_CONNECTOR` DAG task handler.

## Files Modified

- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/ConnectorService.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/ConnectorConnectionRepository.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/GoogleOAuthService.java`
- `services/orchestrator-service/src/test/java/com/orynx/orchestrator/connector/ConnectorOAuthReconnectTest.java`
- `services/orchestrator-service/src/test/java/com/orynx/orchestrator/connector/GoogleOAuthServiceTest.java`
- `docs/ORYNX_FINAL_RELEASE_CLOSURE_REPORT.md`
- `frontend/src/components/Aurora.tsx`
- `frontend/src/components/GlassSurface.tsx`
- `frontend/src/components/HoloMosaic.tsx`
- `frontend/src/components/Particles.tsx`
- `frontend/src/components/designer/NodeInspector.tsx`
- `frontend/src/components/github/GitHubConnectionsView.tsx`
- `frontend/src/components/github/GitHubDeliveryHistoryView.tsx`
- `frontend/src/components/github/GitHubTriggerConfigView.tsx`
- `frontend/src/components/shell/AppShell.tsx`
- `frontend/tests/auth-session.test.ts`
- `frontend/tests/slice3-trigger-lifecycle.test.ts`
- `frontend/verify_ts.js`
- `frontend/next.config.ts`
- `scripts/ops/validate-env.ps1`
- `scripts/ops/validate-env.sh`
- `scripts/e2e/local-staging-e2e.ps1`
- `.env.example`
- `docker-compose.yml`
- `services/gateway-service/src/main/java/com/orynx/gateway/config/GatewaySecurityHeadersWebFilter.java`
- `services/gateway-service/src/test/java/com/orynx/gateway/GatewayCorsTest.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/GoogleOAuthService.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/GoogleSheetsConnectorHandler.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/GoogleDriveConnectorHandler.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/ConnectorService.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/ConnectorController.java`
- `services/orchestrator-service/src/main/java/com/orynx/orchestrator/workflow/dag/DagValidator.java`
- `services/execution-service/src/main/java/com/orynx/execution/handler/GoogleConnectorTaskHandler.java`

Existing unrelated frontend and test changes were preserved.

## Gate Results

| Gate | Status | Evidence | Limitation |
|---|---|---|---|
| Frontend tests | PASS | 226-test frontend suite passed before final security changes; typecheck passed. | Final suite rerun during closure exited successfully. |
| Final frontend test rerun | PASS | 226/226 frontend tests passed; typecheck passed. | None. |
| Gateway CORS/security headers | PASS | 4/4 `GatewayCorsTest` cases passed after clean Maven build. | Unit test is not a penetration test. |
| Live gateway headers | PASS | 401 analytics response included all baseline security headers. | HTTPS/HSTS requires production TLS. |
| Live frontend headers | PASS | `/workflows` returned baseline security headers. | Production deployment not tested. |
| SSRF/HTTP | PASS | 16 SSRF and HTTP remediation tests passed. | No external production penetration test. |
| Webhook/OAuth/authorization | PASS | 28 webhook, OAuth, and authorization tests passed. | Real external operations remain separate. |
| Tenant isolation | PASS | Authorization and ownership tests passed. Live cross-user browser probe passed earlier in isolated verifier. | Cross-tenant external resources not live-tested. |
| Workflow execution | PASS | Diamond DAG completed in live and isolated tests. | Recovery is simulated/disposable. |
| Isolated Docker release | PASS | All 10 isolated containers became healthy; smoke, RBAC, ownership, DAG, and failover checks passed. | Isolated environment only. |
| Database backup | PASS | Custom-format backup created; checksum and 332-entry TOC passed. | Local backup only. |
| Disposable restore | PASS | Restored core workflows, executions, tasks, versions, events, and migration histories. | Active database was not restored. |
| Production environment validation | FAIL | Current local `.env` fails production mode on ephemeral JWT, missing RS256 private key, loopback callback/CORS, and bootstrap settings. | Production secrets and domain are unavailable. |
| Google OAuth connection | PASS | Bootstrap ADMIN login passed. Sheets and Drive OAuth callbacks persisted ACTIVE connections 20 and 22 for `amanyouwaraj@gmail.com`. | Both connections were disconnected as a lifecycle test and not reconnected by the backend; reconnect evidence is BLOCKED. |
| Gmail operations | PASS | Gmail readonly scope persisted. Workflow 122 execution 1323 completed through normal DAG and listed 20 recent inbox message IDs from 201 estimated messages. | No email metadata detail or send operation was tested. |
| Google Sheets operations | PASS | Workflow 120 execution 1319 wrote 9 cells and read initial rows. Workflow 121 execution 1320 updated C1:C3 and reread `Status/Created/Passed`. Real spreadsheet `15OEEH0GAbb1aZdl_AdTCOgf6OYJazx_bge8dJDg0lx8` was opened in Google Sheets and the `AcceptanceTest` tab was visible. | Disconnect/reconnect not persisted. |
| Google Drive operations | PASS | Workflow 123 execution 1326 created `ORYNX-Drive-Acceptance-Test.txt`, retrieved metadata, and reread content. Real file ID `1lXlw91X_VEiZOD8NWCno7vE6S_Od62FI` was opened in Google Drive. | File title/content/provider verification passed. Reconnect lifecycle remains unverified. |
| GitHub operations | PASS | Live account `yashuyouwaraj` and public `yashuyouwaraj/ORYNX` repository access passed. README, open issues, and open PR listings were retrieved. | Read-only live operation did not include mutation or live webhook delivery. |
| GitHub webhook ingress/dedup | PASS | Live local staging E2E executed signed HMAC ingress and duplicate dedup; execution completed. | This proves connector behavior, not a live GitHub account event. |
| Slack operations | BLOCKED | No Slack workspace or test destination was authorized. | Slack workspace authorization and test channel required. |
| Browser desktop | PASS | Authenticated `/workflows` navigation passed at 1280px and 1440px with no horizontal overflow. | No external OAuth consent completed. |
| Browser tablet | PASS | Authenticated `/workflows` navigation passed at 768px with no horizontal overflow. | None. |
| Browser mobile 390px | PASS | 390px workflows page loaded without body overflow earlier. | Rechecked but final auth session had to be restored. |
| Browser 1280px/1440px | PASS | `/workflows` remained authenticated and did not overflow at 1280px or 1440px. | None. |
| Staging deployment | BLOCKED | Existing Docker Compose, release-verifier overlay, health checks, migrations, and live local staging E2E are ready. | No staging domain, HTTPS certificate, DNS, staging host approval, or deployment approval was provided. |
| Production deployment | BLOCKED | Docker Compose/Kubernetes configuration validates. | Domain, DNS, TLS, production secrets, callback, and staging/production access unavailable. |
| Backup scheduling | NOT TESTED | On-demand backup, retention dry-run, and isolated DR drill scripts verified. | No production scheduler or offsite encrypted storage configured. |
| Live local staging E2E | PASS | Conditional DAG, CSV/loop, HTML/switch, child workflow, restart recovery, GitHub ingress/dedup, OAuth URL, and frontend routes passed. | Local environment only; no external provider account operations. |

## Security Verification

### Passed

- RS256/JWKS and Redis revocation behavior passed in isolated verification.
- Protected resources reject missing and malformed JWTs.
- Admin endpoints reject regular users.
- Cross-user workflow ownership is enforced.
- SSRF tests cover private, loopback, link-local, DNS, and redirect constraints.
- Webhook HMAC-SHA256, timestamp replay window, delivery ID, and payload validation passed targeted tests.
- OAuth state secret and AES-GCM connector credential implementation exist.
- Baseline gateway and frontend security headers are now observable.
- CORS rejects disallowed origins.

### Production Configuration Blockers

The current local environment must not be promoted as production because it contains:

- Ephemeral JWT key enablement.
- Admin bootstrap enablement.
- Loopback Google callback and local CORS assumptions.
- No production private signing-key configuration in the validator result.

The environment validator now fails these conditions in `-Production`/`--production` mode.

## Real Integration Results

No live Gmail, Sheets, Drive, or Slack operation is marked PASS. Live read-only GitHub repository access passed.

GitHub:

- PASS: authenticated account identity resolved to `yashuyouwaraj`.
- PASS: public repository `yashuyouwaraj/ORYNX` read successfully.
- PASS: README, open issue list, and open pull-request list retrieved successfully.
- NOT TESTED: live ORYNX webhook delivery, mutation, disconnect/reconnect, and tenant-isolation behavior.

Google OAuth:

- Historical PASS: earlier callbacks, provider operations, and Gmail read-only listing.
- 2026-12-20 LIVE_PROVIDER_VERIFIED: Sheets callback, create/write/read/update, disconnect/reconnect, and post-reconnect read passed.
- 2026-12-20 LIVE_PROVIDER_VERIFIED: Drive callback, create/metadata/content, disconnect/reconnect, and post-reconnect content read passed.
- NOT TESTED: live access-token refresh and revoked-token handling; Gmail sending remains deferred.

## Browser Acceptance

- PASS: user registration and login.
- PASS: protected `/workspace` and `/workflows` navigation after authenticated session.
- PASS: `/workflows` layout at 390px, 768px, 1280px, and 1440px with no horizontal overflow.
- PASS: live Google consent completion and callbacks for Sheets and Drive were verified in the 2026-12-20 UI pass.

## Backup and Recovery

- On-demand backup created at `backups/postgres/`.
- SHA-256 and manifest consistency passed.
- Custom dump TOC contained 332 archive entries.
- Restore into a disposable PostgreSQL database passed.
- Core records and migration history were verified.
- An isolated DR drill passed backup integrity, tamper rejection, unconfirmed-restore rejection, restore, and fixture validation.
- DR timing observed: backup 1s and restore 1s.
- Retention dry-run verified `keep-min=7`, `max-age-days=14`, with no prune performed.
- Existing project data and volumes were not deleted or overwritten.

## Google Workflow Execution Evidence

| Operation | Workflow | Execution | Status | Evidence |
|---|---:|---:|---|---|
| Sheets create | 119 | 1318 | PASS | Provider created spreadsheet `15OEEH0GAbb1aZdl_AdTCOgf6OYJazx_bge8dJDg0lx8` and `AcceptanceTest` worksheet. |
| Sheets write/read/update | 120/121 | 1319/1320 | PASS | 9 cells written; initial rows read; C1:C3 updated; final read returned `Status/Created/Passed`. |
| Gmail read | 122 | 1323 | PASS | 20 message IDs returned from an estimated 201 inbox messages. |
| Drive create/read | 123 | 1326 | PASS | File `1lXlw91X_VEiZOD8NWCno7vE6S_Od62FI` created, metadata retrieved, content reread. |
| Disconnect lifecycle | — | — | PASS | Disconnect returned success for connections 20 and 22; backend listed zero remaining connections. |
| Historical reconnect lifecycle | — | — | BLOCKED (superseded) | Earlier reconnect failed, as recorded historically. |
| 2026-12-20 Sheets reconnect | 5 | 5 | PASS | Connection ID `4` ACTIVE; post-reconnect read returned `UPDATED`. |
| 2026-12-20 Drive reconnect | 6 | 6 | PASS | Connection ID `5` ACTIVE; post-reconnect content read passed. |

## Docker Release Verifier

Final isolated run passed:

- 10/10 containers healthy.
- Smoke and authentication passed.
- Security boundaries passed.
- Diamond DAG completed.
- Execution failover and recovery passed.
- Isolated project cleanup completed.
- No release-verifier containers remained.

## Production Environment Requirements

The following variables require a production operator:

- `ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` or `ORYNX_AUTH_JWT_PRIVATE_KEY_PATH`
- `ORYNX_AUTH_JWT_EPHEMERAL_DEV_KEY_ENABLED=false`
- `ORYNX_AUTH_JWT_LEGACY_HS256_ENABLED=false`
- `ORYNX_JWT_LEGACY_HS256_ENABLED=false`
- `ORYNX_AUTH_BOOTSTRAP_ENABLED=false`
- `ORYNX_SECRETS_MASTER_KEY`
- `ORYNX_CONNECTORS_OAUTH_STATE_SECRET`
- `ORYNX_CORS_ALLOWED_ORIGINS`
- `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI`
- `ORYNX_SECURITY_HSTS_ENABLED=true`
- PostgreSQL, Redis, Kafka, Grafana, and monitoring credentials
- Production domain/TLS/callback configuration
- Staging domain, DNS, HTTPS certificate, and callback configuration

No secret values are included here.

## Exact User Actions Required

1. Verify access-token refresh and revoked-token behavior with the controlled Google account if authorization is provided.
2. Configure live GitHub repository/App webhook access and deliver an authorized provider event.
3. Provide Slack workspace/signing credentials and a safe test destination.
4. Approve Gmail sending and provide a controlled test destination.
5. Supply a production domain and HTTPS/TLS configuration.
6. Supply production signing, encryption, OAuth, database, Redis, Kafka, monitoring, and callback configuration.
7. Approve a staging or production environment for deployment validation.

## Final Recommendation

**NOT READY**

ORYNX has passing local code, security, backup, browser, staging E2E, and isolated release evidence. Google Sheets and Drive live callbacks, operations, disconnect, reconnect, and post-reconnect reads are now verified. GitHub live webhook delivery and Slack live event delivery remain externally blocked. Production deployment remains blocked by unresolved HTTPS/domain/JWT/CORS configuration and staging approval.
