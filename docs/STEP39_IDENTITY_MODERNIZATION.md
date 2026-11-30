# OrynX Step 39 — Cross-Service Identity Modernization (RS256, JWKS, Key Rotation & Distributed Revocation)

## 1. Existing Identity Architecture (Pre-Step 39)
- **Symmetric HS256**: `auth-service` (`JwtService`), `gateway-service` (`GatewayJwtSupport`), `orchestrator-service` (`OrchestratorJwtService`), and `execution-service` (`ExecutionAdminJwtVerifier`) shared a single symmetric `JWT_SECRET` (`>= 256` bits).
- **Gaps Identified**:
  1. Symmetric secret distribution meant every verifying service possessed signing capability.
  2. `planning-service` had no JWT or service-to-service authentication on `/api/v1/plans/**`, relying solely on Docker network trust and Gateway routing.
  3. Downstream services (`gateway-service`, `orchestrator-service`, `execution-service`) did not check token revocation; logged-out or admin-revoked tokens remained valid downstream until `exp`.
  4. `iss` and `aud` checks in downstream services only rejected mismatched values when present, rather than requiring them unconditionally.

## 2. Target Identity Architecture (Step 39)
- **Trusted Issuer (`auth-service`)**: Signs all user JWTs using asymmetric **RS256** (`SHA256withRSA`, `>= 2048`-bit RSA keys) with a `kid` header (`typ=JWT`, `alg=RS256`, `kid=<active-kid>`).
- **Private Key Isolation**: Private signing material (`ORYNX_AUTH_JWT_PRIVATE_KEY_PEM` / `ORYNX_AUTH_JWT_PRIVATE_KEY_PATH`) is injected **only** into `auth-service` and is never distributed to `gateway-service`, `orchestrator-service`, `execution-service`, `planning-service`, or `frontend`.
- **JWKS Public Key Distribution**: `auth-service` exposes `GET /.well-known/jwks.json` (RFC 7517) containing only public RSA parameters (`kty=RSA`, `use=sig`, `alg=RS256`, `kid`, `n`, `e`). Private parameters (`d`, `p`, `q`, `dp`, `dq`, `qi`) are never published.
- **Distributed Redis Revocation**: `auth-service` (`TokenRevocationService`) durably persists revocations in PostgreSQL (`auth_revoked_tokens` and `users.tokens_valid_after`) and propagates them to Redis. All participating services (`gateway-service`, `orchestrator-service`, `execution-service`, `planning-service`) check Redis before accepting a token.

## 3. JWT Lifecycle & Claims Contract
Every user JWT issued by `auth-service` includes:
- **Header**: `typ=JWT`, `alg=RS256`, `kid=<activeKeyId>`
- **Claims**:
  - `iss`: `orynx-auth` (required by all verifiers)
  - `aud`: `orynx-platform` (required by all verifiers; `planning-service` accepts `orynx-platform` or `orynx-planning`)
  - `sub`: normalized user email (required, non-blank)
  - `jti`: UUID v4 (required, non-blank)
  - `iat`: issued-at timestamp (required, rejected if in future beyond `clockSkewSeconds`)
  - `exp`: expiration timestamp (required, default `3600000ms` / 1h)
  - `userId`: numeric user ID (required for user endpoints)
  - `role`: `USER` or `ADMIN`
  - `token_type`: `user`
- **Clock Skew**: `0s` by default (`orynx.jwt.clock-skew-seconds=0`).
- **Algorithm Pinning**: All verifiers pin `RS256` and reject `alg=none`, `HS256` (unless explicit migration mode is enabled), and arbitrary algorithms.

## 4. Key Management & Rotation Lifecycle
- **Configuration (`application.properties`)**:
  - `orynx.auth.jwt.active-key-id` (`ORYNX_AUTH_JWT_ACTIVE_KEY_ID`, default `orynx-key-1`)
  - `orynx.auth.jwt.private-key-pem` (`ORYNX_AUTH_JWT_PRIVATE_KEY_PEM`) or `orynx.auth.jwt.private-key-path` (`ORYNX_AUTH_JWT_PRIVATE_KEY_PATH`)
  - `orynx.auth.jwt.public-key-pem` / `orynx.auth.jwt.public-key-path` (optional; derived from CRT private key if omitted)
  - `orynx.auth.jwt.additional-public-keys.<kid>` (optional previous public keys for overlap across restarts)
  - `orynx.auth.jwt.ephemeral-dev-key-enabled` (`false` by default; `auth-service` fails closed at startup if no private key is configured and this flag is `false`)
- **JWKS Consumer Caching & Anti-Abuse**:
  - `orynx.jwt.jwks-uri` (`http://auth-service:8081/.well-known/jwks.json` in Docker)
  - SSRF protection: `orynx.jwt.jwks-allowed-hosts` (`auth-service,localhost,127.0.0.1`), `http`/`https` only, no embedded credentials, no redirects, `jku`/`x5u` headers ignored.
  - Bounded cache TTL (`300s`) and refresh cooldown (`10s`) prevent unknown-`kid` refresh floods.
- **Rotation Sequence**:
  1. `POST /api/v1/admin/auth/keys/rotate` (`ADMIN` only) generates a fresh RSA-2048 keypair with a new `kid`, sets it active for signing, and retains previous public key(s) in `/.well-known/jwks.json`.
  2. Downstream services discover the new `kid` on next cache refresh or cooldown-allowed lookup.
  3. Existing tokens signed with the previous `kid` continue to verify during the overlap window.
  4. `POST /api/v1/admin/auth/keys/{kid}/retire` removes the old `kid` from JWKS after `jwt.expiration + clockSkew`.
- **Emergency Key Compromise Procedure**:
  1. Call `POST /api/v1/admin/auth/keys/{compromisedKid}/retire?emergency=true` (atomically rotates to a fresh keypair and immediately purges the compromised `kid` from JWKS).
  2. Wait at most `orynx.jwt.jwks-min-refresh-interval-seconds` / `jwks-cache-ttl-seconds` (or restart downstream services for immediate cache clear).
  3. For affected users, call `POST /api/v1/admin/auth/users/{userId}/revoke`.

## 5. Distributed Redis Revocation Architecture
- **Key Format & Bounded TTL**:
  - Single-token logout: `orynx:auth:revoked:jti:<sha256-hex(jti)>` -> `"1"`, TTL = `max(1, exp - now)` seconds.
  - User-wide revocation (`tokens_valid_after` & role changes): `orynx:auth:revoked:user:<userId>:valid_after` -> epoch millis, TTL = `orynx.auth.revocation.user-valid-after-ttl-seconds` (default `3660s`).
  - Hashing `jti` with SHA-256 prevents Redis key injection and avoids storing raw token identifiers. Full JWTs are never stored in Redis or logged.
- **Fail-Closed Behavior**:
  - `orynx.jwt.revocation.fail-closed=true` (default) across all 5 services.
  - If Redis is unreachable during logout (`auth-service`) or token verification (`gateway-service`, `orchestrator-service`, `execution-service`, `planning-service`), the request is rejected (`503 Service Unavailable` / `401 Unauthorized` in outbox admin verifier) rather than bypassing revocation.

## 6. Service-to-Service Identity & Audience Boundaries
- `planning-service` (`PlanningAuthFilter`) enforces fail-closed authentication on `/api/v1/plans/**` (excluding `/actuator/health*`):
  - **User-initiated calls via Gateway**: Verified via RS256 JWKS + Redis revocation (`aud` in `{orynx-platform, orynx-planning}`).
  - **Orchestrator -> Planning (`PlanningClient` / `WebClientConfig`)**: Propagates the validated `Authorization: Bearer <token>` from `UserContext` (cleared in `finally`), or `X-Service-Auth` constant-time credential (`ORYNX_INTERNAL_SERVICE_AUTH_TOKEN`) when configured for non-user background calls.

## 7. HS256 Migration & Backward Compatibility
- Legacy HS256 verification is **disabled by default** (`orynx.auth.jwt.legacy-hs256-enabled=false`, `orynx.jwt.legacy-hs256.enabled=false`).
- Previously issued HS256 tokens are rejected with `401 Unauthorized` unless an operator explicitly enables legacy migration mode during a controlled rolling upgrade window (still subject to `exp`, `iss`, `aud`, `jti`, and Redis revocation).

## 8. Observability
Bounded, low-cardinality Micrometer counters (no JWTs, keys, emails, or user IDs in tags):
- `orynx.jwt.validation.failures{service, reason}`
- `orynx.jwks.refresh{service, outcome}`
- `orynx.jwt.revocation.checks{service, outcome}`
- `orynx.auth.key.rotations{outcome}`
- `orynx.auth.revocation.redis.operations{outcome}`

## 9. Known Limitations & Step 40+ Considerations
- In-memory key rotation via `AdminAuthController` updates the local `auth-service` instance; multi-instance `auth-service` deployments should inject rotated keys via external secret management (e.g., Vault/KMS + mounted PEM/additional public keys).
- Redis `valid_after` keys have bounded TTL (`3660s`) aligned with default `JWT_EXPIRATION=3600000ms`; if `JWT_EXPIRATION` is increased, `ORYNX_AUTH_REVOCATION_USER_VALID_AFTER_TTL_SECONDS` must be increased accordingly.
- Live WebSocket STOMP revocation and mid-flight pause/resume were not exercised in the automated live Compose script (`verify-release.ps1`).
