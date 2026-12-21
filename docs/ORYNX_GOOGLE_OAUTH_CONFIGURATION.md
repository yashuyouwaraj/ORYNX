# ORYNX Google OAuth Configuration & Diagnostics Guide

**Updated:** staging acceptance procedure
**Owning Service:** `orchestrator-service` (`com.orynx.orchestrator.connector.GoogleOAuthService`, `ConnectorController`)  
**Current evidence:** Google Sheets and Drive live operations were verified in
the 2026-12-20 release pass. A live forced refresh followed by an operation and
persisted-status check remains `NOT_TESTED`; no live refresh was attempted in
this documentation pass.

---

## 1. Architecture & Request Flow

Google OAuth 2.0 authorization URL generation, CSRF HMAC state signing/verification, authorization code exchange, token refresh, and revocation are owned by **`orchestrator-service`** (`services/orchestrator-service/src/main/java/com/orynx/orchestrator/connector/GoogleOAuthService.java`), not `auth-service` or the Next.js frontend.

- **Configuration Diagnostic Endpoint:** `GET /api/v1/connectors/oauth/google/status` (`ConnectorController.googleOAuthStatus`)
  - Returns `{ configured, missingVariables, redirectUri, frontendRedirectUrl }` without ever exposing secret values.
- **Authorization URL Endpoint:** `GET /api/v1/connectors/oauth/{provider}/authorize` (`GMAIL`, `GOOGLE_SHEETS`, `GOOGLE_DRIVE`)
  - Validates both `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET`; when missing, returns HTTP `400` with `requestId` and exact missing variable name(s).
- **Callback Endpoint:** `GET /api/v1/connectors/oauth/{provider}/callback`
  - Verifies HMAC-SHA256 signed `state` (`ORYNX_CONNECTORS_OAUTH_STATE_SECRET`), exchanges `code` with `https://oauth2.googleapis.com/token`, encrypts tokens via `ConnectorCredentialService`, and redirects to `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL`.

---

## 2. Exact Environment Variables

| Variable Name | Owning Service | Purpose | Required | Example Format | Secret Classification |
|---|---|---|---|---|---|
| `GOOGLE_OAUTH_CLIENT_ID` | `orchestrator-service` | Google Cloud OAuth 2.0 Web Client ID | Yes (for Google OAuth) | `1234567890-abc.apps.googleusercontent.com` | Semi-public identifier (user-supplied) |
| `GOOGLE_OAUTH_CLIENT_SECRET` | `orchestrator-service` | Google Cloud OAuth 2.0 Client Secret | Yes (for Google OAuth) | `GOCSPX-your-client-secret` | **Secret** (user-supplied) |
| `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` | `orchestrator-service` | HMAC-SHA256 key for OAuth CSRF `state` | Yes | 32+ random bytes, provisioned by secret manager | **Secret** |
| `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` | `orchestrator-service` | Authorized callback URL registered in Google Cloud Console | Yes | `http://localhost:8080/api/v1/connectors/oauth/google/callback` | Non-secret |
| `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` | `orchestrator-service` | Frontend URL redirected after OAuth callback | Yes | `http://localhost:3000/integrations` | Non-secret |

Spring Boot bindings in `services/orchestrator-service/src/main/resources/application.properties`:
- `orynx.connectors.google.client-id=${GOOGLE_OAUTH_CLIENT_ID:}`
- `orynx.connectors.google.client-secret=${GOOGLE_OAUTH_CLIENT_SECRET:}`
- `orynx.connectors.google.redirect-uri=${ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI:http://localhost:8080/api/v1/connectors/oauth/google/callback}`
- `orynx.connectors.oauth-state-secret=${ORYNX_CONNECTORS_OAUTH_STATE_SECRET:orynx-dev-oauth-state-secret-change-in-prod}`
- `orynx.connectors.frontend-redirect-url=${ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL:http://localhost:3000/integrations}`

For staging/production, use operator-owned HTTPS callback and frontend URLs and
inject the OAuth client secret and state secret from the deployment secret
manager. The local values below are development-only.

---

## 3. Copy-Ready `.env` Template (Google OAuth)

```dotenv
# Google Cloud Console -> APIs & Services -> Credentials -> OAuth 2.0 Client ID (Web application)
# Authorized redirect URI must match ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI below.
GOOGLE_OAUTH_CLIENT_ID=replace_with_your_google_oauth_client_id.apps.googleusercontent.com
GOOGLE_OAUTH_CLIENT_SECRET=replace_with_your_google_oauth_client_secret

# Replace using the approved secret manager; do not print secret values.
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=replace_with_64_char_hex_oauth_state_secret

# Gateway / Frontend redirect URIs
ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI=http://localhost:8080/api/v1/connectors/oauth/google/callback
ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL=http://localhost:3000/integrations
```

For local development only, after updating `.env`, recreate only `orchestrator-service`:
```powershell
docker compose up -d --force-recreate orchestrator-service
```

---

## 4. Refresh lifecycle acceptance

### Automated evidence

`GoogleOAuthServiceTest` covers expired access-token refresh, encrypted
credential persistence, invalid/revoked grant expiry, and HTTP 429 handling
that keeps the connection `ACTIVE` with a sanitized temporary error. OAuth
state tests reject tampering and expiry. `getValidAccessToken` uses a
transaction and a pessimistic connection-row lock before refreshing; the
live concurrent-refresh behavior still requires the controlled procedure
below. Automated fixtures are not provider-live evidence.

Run the focused automated tests from `services/orchestrator-service`:

```powershell
.\mvnw.cmd -B test "-Dtest=GoogleOAuthServiceTest,ConnectorOAuthReconnectTest"
```

### Authorized staging procedure

1. Sign into staging as the authorized owner. Inspect only the dedicated test
   connection's provider, connection ID, `ACTIVE` status, and access-token
   expiry. Never retrieve or display credential values.
2. Use an explicitly authorized test connection. Allow its access token to
   expire naturally or use an approved test-only expiry mechanism; do not edit
   a real user's stored token or revoke a real user's grant.
3. Perform a real read-only Sheets or Drive operation that requires a refresh.
   Confirm the provider operation succeeds and the connection remains `ACTIVE`.
4. Verify persisted status and updated expiry using the supported UI/API or
   authorized database view, without selecting or logging token/ciphertext
   fields. Record the request/execution correlation and connection ID.
5. Test `invalid_grant`/revocation only with an explicitly authorized
   disposable test account. Confirm that only this connection transitions to
   `EXPIRED`; do not revoke or disconnect an existing user's connection.
6. Temporary 429/provider failures must leave the connection `ACTIVE` and
   retain only a sanitized error. Existing automated tests cover this path;
   never deliberately rate-limit a real account.
7. For concurrent refresh, issue two simultaneous read-only operations against
   the expired dedicated test connection. Confirm both complete or fail safely,
   one consistent persisted credential set is retained, and status is correct.
   Compare only status/expiry metadata, never token values.
8. Disconnect/reconnect is outside this refresh test. Do it only for the
   dedicated test connection and only when authorized.

Evidence must separate:

- `AUTOMATED_TEST_VERIFIED`: mocked success, invalid/revoked response, 429,
  state validation, and encryption assertions.
- `LIVE_PROVIDER_VERIFIED`: actual provider refresh, post-refresh operation,
  and persisted status/expiry observed in an authorized staging account.
- `NOT_TESTED`: live expiry/refresh, live 429, concurrent live refresh, or
  disposable invalid-grant handling not actually performed.

Do not include tokens, client secrets, email addresses not needed for the
authorized record, or raw OAuth payloads in the release report.
