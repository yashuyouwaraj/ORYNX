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

## 8. Limitations, Current Status & Deferred Work
1. **Current State Note (Phase 12):** Above sections capture the Step 36 baseline. Current code has since implemented RS256 JWKS signing/rotation and fail-closed Redis JWT revocation propagation across services (`ORYNX_AUTH_REVOCATION_REDIS_FAIL_CLOSED=true`, `ORYNX_JWT_REVOCATION_FAIL_CLOSED=true`).
2. **Historical Credential Exposure:** Previously exposed dev `REDIS_PASSWORD` / `POSTGRES_PASSWORD` values in Git history and weak local `POSTGRES_MONITOR_PASSWORD` are tracked for authorized rotation and history cleanup in [SECURITY_REMEDIATION_AND_ROTATION_PLAN.md](./SECURITY_REMEDIATION_AND_ROTATION_PLAN.md).
3. **CI Secret Scanning:** `.github/workflows/security.yml` runs Gitleaks, Trivy, `npm audit`, and CodeQL (covering all 7 Java services) on `push` and `pull_request` to `main` as well as `workflow_dispatch`.
4. **Live Multi-Container Verification:** Step 36 is verified via PostgreSQL 17 Testcontainers, Spring Security MockMvc, Gateway WebFlux tests, and `docker compose config -q`.

---

## 9. Phase 13 / Step 29: `HTTP_CALL` Security, Governance & NetworkPolicy Defense-in-Depth

| Workstream | Status | Evidence Summary |
|---|---|---|
| WS-1: HTTP & SSRF hardening | `COMPLETE` (`IMPLEMENTED` / `UNIT/INTEGRATION TESTED`) | Allowed ports (`80,443` dev / `443` prod/staging), fail-closed empty prod allowlist, IPv4/IPv6 special-range blocking, DNS pinning, redirect revalidation, bracketed IPv6 `Host`, URL-secret ban, encoded secret redaction |
| WS-2: Secret vault & key ring | `COMPLETE` (`IMPLEMENTED` / `UNIT/INTEGRATION TESTED`) | Versioned AES-256-GCM key ring (`orynx.secrets.key-ring`), `V26__harden_user_secrets_lifecycle.sql`, expiry/revocation/audit, read-only `DatabaseSecretResolver` |
| WS-3: Enterprise HTTP governance | `IMPLEMENTED` (`UNIT/INTEGRATION TESTED`) | `V27__add_enterprise_http_policy.sql`, `HttpActionCanonicalizer` (`orynx-http-action-v1`), `HttpCallGovernanceService`, mandatory fail-closed `enterprise_audit_events` |
| WS-3R: Execution governance gate | `COMPLETE` (`UNIT/INTEGRATION TESTED`) | `InternalHttpGovernanceController`, `OrchestratorHttpGovernanceClient`, `HttpCallTaskHandler` pre-secret gate, bounded `orynx.dag.http.governance` metric |
| WS-3R.1: Approval lifecycle hardening | `PARTIALLY COMPLETE` | Server-bound `PENDING` payload, `HumanWaitService` reserved-key stripping (incl. `consumedAt`), task left incomplete on `HTTP_CALL` approve, DB wait recovery, fail-closed prod/staging base URL |
| WS-3R.2: Org identity & PG17 CAS | `PARTIALLY COMPLETE` | Authoritative single-active-org resolution from `enterprise_memberships` (`DENY_AMBIGUOUS_ORG` on multi-org); PG17 16-thread CAS (`1` winner) + `EmbeddedKafka` |
| WS-3R.3: Cross-process acceptance | `PARTIALLY COMPLETE` | Separate orchestrator Spring Boot JVM + child `-Xmx128m` `execution-service` driver JVM + PG17 + `EmbeddedKafka` + mock provider |
| WS-3R.4: Restart & response-loss | `PARTIALLY COMPLETE` | Orchestrator stop/restart recovery + dropping TCP proxy response-loss + full `execution-service` Spring Boot context (`74/74` pass). Simultaneous 4-process (`orch+exec+Kafka+PG17`) run deferred (~1.49 GB free RAM vs ~1.83 GB est.) |
| WS-5: K8s egress NetworkPolicy & docs | `STATICALLY VALIDATED` (`DEPLOYMENT DEFERRED`) | `infra/kubernetes/60-network-policies.yaml`, `10-configmaps.yaml`, `tests/validate_network_policies.py`. **CNI enforcement NOT tested live** (K8s disabled) |

### Defense-in-Depth & Known Limitations
- **Canonical hash:** `orynx-http-action-v1` binds `orgId`, `userId`, `missionId`, `workflowId`, `executionId`, `taskKey`, `method`, `scheme`, `host`, `port`, `path`, raw `query`, `bodySha256`, sorted `secretRefs`, and `policyVersion`. Intentionally omits `generation` so pause (`gen N`) → resume (`gen N+1`) remains hash-stable; generation is fenced independently via DB `execution_generation`.
- **Multi-org limitation:** `workflows` and `missions` have no `org_id` column; multi-org principals fail closed (`DENY_AMBIGUOUS_ORG`). Multi-org workflow selection is **RECOMMENDED FUTURE WORK**.
- **NetworkPolicy limitation:** Standard `networking.k8s.io/v1` `NetworkPolicy` is **not** FQDN-aware and IPv4 `ipBlock` does not restrict IPv6 `::/0`. It does **not** replace `SsrfProtectionValidator` DNS-pinning, enterprise policy, HITL approval, or secret isolation.
- **Deployment status:** `DEPLOYMENT DEFERRED` — live Docker Compose stack runs pre-WS-3 images and live DB remains at `V25`. Not production-certified.
