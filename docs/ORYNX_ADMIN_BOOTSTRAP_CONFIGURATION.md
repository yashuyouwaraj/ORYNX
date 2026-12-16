# ORYNX Administrator Bootstrap & Secrets Configuration Guide

**Date:** 2026-12-17  
**Owning Service:** `auth-service` (`com.orynx.auth.security.AdminBootstrapService`)

---

## 1. Admin Bootstrap Design (`AdminBootstrapService.java`)

- **Disabled by default:** `orynx.auth.bootstrap.enabled` defaults to `false`.
- **Idempotent & concurrency-safe:** Uses PostgreSQL advisory lock `360001L`.
- **Non-destructive:** Never overwrites an existing administrator's password on restart and refuses to silently elevate an existing `USER` account.
- **Password security:** Enforces `PasswordPolicyValidator` (default minimum length `12`, upper/lower/digit/special) and hashes with `PasswordEncoder`.
- **Audit trail:** Records bootstrap provisioning in `AuthRoleAudit`.
- **Single login flow:** There is one `/login` page for all accounts; roles (`USER` / `ADMIN`) are resolved strictly by `auth-service` from the database and signed into JWT claims.

---

## 2. Exact Environment Variables

| Category | Variable Name | Consuming Service | Purpose | Required | Secret Classification |
|---|---|---|---|---|---|
| Admin Bootstrap | `ORYNX_AUTH_BOOTSTRAP_ENABLED` | `auth-service` | Enables initial admin provisioning (`true` / `false`) | Optional (keep `false` after setup) | Non-secret |
| Admin Bootstrap | `ORYNX_AUTH_BOOTSTRAP_EMAIL` | `auth-service` | Initial administrator email | When bootstrap enabled | Config |
| Admin Bootstrap | `ORYNX_AUTH_BOOTSTRAP_PASSWORD` | `auth-service` | Initial administrator password (>=12 chars, strong) | When bootstrap enabled | **Secret** |
| JWT Signing | `AUTH_JWT_SIGNING_KEYS_JSON` / `AUTH_JWT_ACTIVE_KEY_ID` | `auth-service` (+ JWKS) | Asymmetric/keyed JWT signing & rotation | Yes (prod) | **Secret** |
| Internal Service Auth | `ORYNX_INTERNAL_SERVICE_AUTH_TOKEN` | `orchestrator-service`, `execution-service`, `planning-service`, `memory-service`, `realtime-service` | Service-to-service authentication | Yes | **Secret** |
| OAuth State | `ORYNX_CONNECTORS_OAUTH_STATE_SECRET` | `orchestrator-service` | HMAC-SHA256 signing for Google OAuth `state` | Yes | **Secret** |
| Google OAuth | `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET` | `orchestrator-service` | Google OAuth 2.0 Web App credentials | For Google connectors | Client ID + **Secret** |

Docker Compose (`docker-compose.yml`) propagates `ORYNX_AUTH_BOOTSTRAP_ENABLED`, `ORYNX_AUTH_BOOTSTRAP_EMAIL`, and `ORYNX_AUTH_BOOTSTRAP_PASSWORD` exclusively to `auth-service`.

---

## 3. Copy-Ready `.env` Template (Placeholders Only)

```dotenv
# 1. Admin Bootstrap (auth-service only — set back to false after initial ADMIN creation)
ORYNX_AUTH_BOOTSTRAP_ENABLED=true
ORYNX_AUTH_BOOTSTRAP_EMAIL=admin@your-domain.com
ORYNX_AUTH_BOOTSTRAP_PASSWORD=ReplaceWithStrong!12CharPassword

# 2. Internal Service Authentication (shared across backend services)
ORYNX_INTERNAL_SERVICE_AUTH_TOKEN=replace_with_random_internal_service_token

# 3. OAuth State Signing (orchestrator-service)
ORYNX_CONNECTORS_OAUTH_STATE_SECRET=replace_with_64_char_hex_secret

# 4. Google OAuth Credentials (orchestrator-service)
GOOGLE_OAUTH_CLIENT_ID=replace_with_google_client_id.apps.googleusercontent.com
GOOGLE_OAUTH_CLIENT_SECRET=replace_with_google_client_secret
ORYNX_CONNECTORS_GOOGLE_REDIRECT_URI=http://localhost:8080/api/v1/connectors/oauth/google/callback
ORYNX_CONNECTORS_FRONTEND_REDIRECT_URL=http://localhost:3000/integrations
```

After initial startup creates the admin account, set `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` and recreate `auth-service`:
```powershell
docker compose up -d --force-recreate auth-service
```
