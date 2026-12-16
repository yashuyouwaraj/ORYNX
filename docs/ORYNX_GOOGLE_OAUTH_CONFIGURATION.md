# ORYNX Google OAuth Configuration & Diagnostics Guide

**Date:** 2026-12-17  
**Owning Service:** `orchestrator-service` (`com.orynx.orchestrator.connector.GoogleOAuthService`, `ConnectorController`)  
**Live Google OAuth Consent Status:** `BLOCKED_ON_EXTERNAL_CREDENTIALS` (live `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` are not yet supplied in `.env`)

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
| `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` | `orchestrator-service` | HMAC-SHA256 key for OAuth CSRF `state` | Yes | 64-char hex (`openssl rand -hex 32`) | **Secret** |
| `ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI` | `orchestrator-service` | Authorized callback URL registered in Google Cloud Console | Yes | `http://localhost:8080/api/v1/connectors/oauth/google/callback` | Non-secret |
| `ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL` | `orchestrator-service` | Frontend URL redirected after OAuth callback | Yes | `http://localhost:3000/integrations` | Non-secret |

Spring Boot bindings in `services/orchestrator-service/src/main/resources/application.properties`:
- `orynx.connectors.google.client-id=${GOOGLE_OAUTH_CLIENT_ID:}`
- `orynx.connectors.google.client-secret=${GOOGLE_OAUTH_CLIENT_SECRET:}`
- `orynx.connectors.google.redirect-uri=${ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI:http://localhost:8080/api/v1/connectors/oauth/google/callback}`
- `orynx.connectors.oauth-state-secret=${ORYNX_CONNECTORS_OAUTH_STATE_SECRET:orynx-dev-oauth-state-secret-change-in-prod}`
- `orynx.connectors.frontend-redirect-url=${ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL:http://localhost:3000/integrations}`

---

## 3. Copy-Ready `.env` Template (Google OAuth)

```dotenv
# Google Cloud Console -> APIs & Services -> Credentials -> OAuth 2.0 Client ID (Web application)
# Authorized redirect URI must match ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI below.
GOOGLE_OAUTH_CLIENT_ID=replace_with_your_google_oauth_client_id.apps.googleusercontent.com
GOOGLE_OAUTH_CLIENT_SECRET=replace_with_your_google_oauth_client_secret

# Generate with: openssl rand -hex 32
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=replace_with_64_char_hex_oauth_state_secret

# Gateway / Frontend redirect URIs
ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI=http://localhost:8080/api/v1/connectors/oauth/google/callback
ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL=http://localhost:3000/integrations
```

After updating `.env`, recreate only `orchestrator-service`:
```powershell
docker compose up -d --force-recreate orchestrator-service
```

---

## 4. Verification Results

- **Unit Tests (`GoogleOAuthServiceTest`):** `mvnw.cmd -B test -Dtest=GoogleOAuthServiceTest` -> `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0 (BUILD SUCCESS)`.
  - Verified missing `GOOGLE_OAUTH_CLIENT_ID` & `GOOGLE_OAUTH_CLIENT_SECRET` diagnostics.
  - Verified authorization URL generation with least-privilege scopes (`gmail.readonly`, `spreadsheets.readonly`, `drive.readonly` + `userinfo.email`) and signed HMAC state for `GMAIL`, `GOOGLE_SHEETS`, and `GOOGLE_DRIVE`.
  - Verified tampered/expired state rejection.
- **Live Docker Runtime (`http://localhost:8080`):**
  - `GET /api/v1/connectors/oauth/google/status` -> HTTP `200` with `{"configured":false,"missingVariables":["GOOGLE_OAUTH_CLIENT_ID","GOOGLE_OAUTH_CLIENT_SECRET"],"redirectUri":"http://localhost:8080/api/v1/connectors/oauth/google/callback","frontendRedirectUrl":"http://localhost:3000/integrations"}`.
  - `GET /api/v1/connectors/oauth/GMAIL/authorize` -> HTTP `400` with `"Google OAuth is not configured on this server (missing GOOGLE_OAUTH_CLIENT_ID, GOOGLE_OAUTH_CLIENT_SECRET)"` and `requestId`.
- **Live Google Consent Flow:** `BLOCKED_ON_EXTERNAL_CREDENTIALS` until `GOOGLE_OAUTH_CLIENT_ID` and `GOOGLE_OAUTH_CLIENT_SECRET` are populated in `.env`.
