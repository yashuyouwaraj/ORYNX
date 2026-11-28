# OrynX Identity, Authentication & Access Security Architecture (Step 36)

## 1. Overview
Step 36 hardens OrynX's identity, authentication, authorization, and JWT lifecycle across `auth-service`, `gateway-service`, `orchestrator-service`, and `execution-service` while preserving existing workflows and rolling-upgrade compatibility.

## 2. Controlled ADMIN Bootstrap & Audited Role Management
- **Public Registration (`POST /api/v1/users/register`)**: Always assigns `USER` role (ignores caller-supplied roles), normalizes email (trim + lowercase), enforces `PasswordPolicyValidator`, rejects duplicate emails with `409 Conflict`, and returns a safe `UserResponse` DTO (omitting the BCrypt password hash).
- **Explicit ADMIN Bootstrap (`AdminBootstrapService`)**:
  - Disabled by default (`ORYNX_AUTH_BOOTSTRAP_ENABLED=false`). Contains zero hardcoded credentials.
  - When enabled (`ORYNX_AUTH_BOOTSTRAP_ENABLED=true` with `ORYNX_AUTH_BOOTSTRAP_EMAIL` and `ORYNX_AUTH_BOOTSTRAP_PASSWORD`), validates email format and full password policy, creates the initial `ADMIN` account, and writes an immutable `auth_role_audit` record (`BOOTSTRAP_ADMIN`).
  - **Idempotent**: Re-running with the same existing `ADMIN` email is a safe no-op.
  - **Fail-Safe**: Refuses startup (`IllegalStateException`) if credentials are missing/weak OR if the configured email already belongs to an existing `USER` (silent elevation is prohibited).
  - **Operational Practice**: Disable `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` and clear `ORYNX_AUTH_BOOTSTRAP_PASSWORD` after initial provisioning.
- **Post-Bootstrap Role Changes (`POST /api/v1/admin/auth/users/{userId}/role`)**:
  - Requires verified `ADMIN` role at both Gateway and `auth-service`.
  - Requires non-blank `reason`, prevents demoting the last remaining `ADMIN` (`403`), records immutable `auth_role_audit`, and immediately revokes the target user's prior JWTs (`tokens_valid_after = now`).

## 3. Password Policy & Hashing
- **Hashing**: Adaptive `BCryptPasswordEncoder` (compatible with existing stored hashes). Plaintext passwords are never stored or logged.
- **Policy (`PasswordPolicyValidator`)**: Applied consistently on both public registration and ADMIN bootstrap:
  - Minimum length: `12` characters (`ORYNX_AUTH_PASSWORD_MIN_LENGTH`).
  - Maximum UTF-8 byte length: `72` bytes (prevents BCrypt silent truncation and DoS).
  - Rejects blank values, ISO control characters, password equal to account email, and a local denylist of common breached passwords (no external calls).

## 4. Account Enumeration Prevention & Login Abuse Protection
- **Anti-Enumeration**: Unknown account, incorrect password, and disabled account (`enabled=false`) all return identical `401 Unauthorized` with `{"success":false,"message":"Invalid email or password","data":null}`. Nonexistent accounts execute a constant-work dummy BCrypt verification to mitigate timing side-channels.
- **Distributed Brute-Force Protection (`LoginAbuseProtectionService`)**:
  - Backed by PostgreSQL `auth_login_attempts` (row-locked `FOR UPDATE` + atomic `INSERT ... ON CONFLICT`) keyed by SHA-256 hash of normalized email and client IP — works safely across multiple `auth-service` instances under concurrency.
  - Progressive exponential lockout (`60s -> 120s -> 240s -> ...` up to `900s`) after `5` failed attempts (`20` per IP), returning `429 Too Many Requests` with `Retry-After` header.
  - Bounded expiring state (`expires_at`) with scheduled cleanup; resets on successful login.
  - **Fail-Closed**: Database unavailability returns `503 Service Unavailable` rather than bypassing throttling.

## 5. JWT Lifecycle, Validation & Revocation
- **Issuance (`JwtService`)**: Emits `HS256` JWTs with `jti` (UUID), `iss` (`orynx-auth`), `aud` (`orynx-platform`), `sub`, `userId`, `role`, `iat`, `exp`.
- **Cross-Service Verification**: `auth-service`, `gateway-service`, `orchestrator-service`, and `execution-service` all enforce `>= 32`-byte secrets, exact `HS256` algorithm (blocking algorithm confusion), strict expiration (`0s` default clock skew, configurable in `auth-service`), and reject foreign `iss`/`aud` claims.
- **Revocation (`TokenRevocationService`)**:
  - `POST /api/v1/users/logout`: revokes caller's current `jti` in `auth_revoked_tokens` until `exp`.
  - `POST /api/v1/admin/auth/users/{userId}/revoke`: ADMIN revokes all prior tokens for a specific `userId` via `users.tokens_valid_after`, without affecting unrelated users.
  - Enforced fail-closed in `auth-service` `JwtAuthenticationFilter`.

## 6. Authorization Matrix

| Endpoint Category | Public | USER | ADMIN | Enforced At |
|---|---|---|---|---|
| `GET /actuator/health/**`, `GET /api/v1/auth/health` | Yes | Yes | Yes | Gateway + Service |
| `POST /api/v1/users/register`, `POST /api/v1/users/login` | Yes | Yes | Yes | Gateway + `auth-service` |
| `POST /api/v1/users/logout`, `GET /api/v1/users/profile` | No (401) | Yes | Yes | Gateway + `auth-service` |
| `GET /api/v1/users/admin`, `/api/v1/admin/auth/**` | No (401) | No (403) | Yes | Gateway + `auth-service` |
| `/api/v1/workflows/**`, `/api/v1/secrets/**` | No (401) | Owner | Owner | Gateway + `orchestrator-service` |
| `/api/v1/admin/outbox/orchestrator/**` | No (401) | No (403) | Yes | Gateway + `orchestrator-service` |
| `/api/v1/admin/outbox/execution/**` | No (401) | No (403) | Yes | Gateway + `execution-service` |

## 7. Security Observability
Bounded Micrometer counters in `AuthSecurityMetrics` (zero email/userId/IP/JWT labels):
- `orynx.auth.login.attempts{outcome="success|failure|throttled|error"}`
- `orynx.auth.registrations{outcome="success|rejected_policy|duplicate"}`
- `orynx.auth.tokens.revoked{scope="single|user_all"}`
- `orynx.auth.admin.role.changes{action="bootstrap_admin|role_updated"}`
- `orynx.auth.authorization.failures{reason="invalid_token|revoked_token|forbidden"}`
- `orynx.auth.security.infra.errors{component="abuse_protection|revocation"}`

## 8. Limitations & Deferred Work
1. **Gateway / Downstream Revocation Propagation**: Single-token (`jti`) and per-user (`tokens_valid_after`) revocations are enforced immediately and fail-closed in `auth-service`; downstream stateless JWT verification in `gateway-service`, `orchestrator-service`, and `execution-service` relies on short token TTL (`1h` default) until a dedicated low-latency distributed revocation cache (e.g., Redis/JWKS introspection) is added in a future step.
2. **Asymmetric Signing & Refresh Tokens**: Asymmetric RS256/ES256 JWKS key rotation and refresh-token rotation are deferred to a future identity milestone to avoid breaking existing HS256 consumers.
3. **Live Multi-Container Verification**: Step 36 is verified via PostgreSQL 17 Testcontainers, Spring Security MockMvc, Gateway WebFlux tests, and `docker compose config -q`.
