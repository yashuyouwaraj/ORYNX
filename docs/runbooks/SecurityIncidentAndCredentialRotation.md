# Runbook: Security Incident Response & Credential Rotation

## 1. Suspected Account or Token Compromise
1. **Revoke a specific user's active tokens** (requires `ADMIN` JWT):
   `POST /api/v1/admin/auth/users/{userId}/revoke` with `{"reason": "Incident #<id> token revocation"}`.
2. **Audit role changes**:
   `GET /api/v1/admin/auth/users/{userId}/role-audit`.
3. **Note on downstream stateless TTL**: Immediate revocation applies in `auth-service`; downstream services (`gateway`, `orchestrator`, `execution`) enforce `exp`. For emergency global invalidation across all services, rotate `JWT_SECRET` (below).

## 2. Rotating `JWT_SECRET`
1. Generate a new cryptographically random secret (>= 32 bytes): `openssl rand -base64 48`.
2. Update `JWT_SECRET` in the deployment secret store / `.env` (never commit to Git).
3. Restart `auth-service`, `gateway-service`, `orchestrator-service`, and `execution-service` together (all share `JWT_SECRET`).
4. Confirm old tokens return `401 Unauthorized` and new logins succeed.

## 3. Rotating `ORYNX_SECRETS_MASTER_KEY` (Secrets Vault)
1. Never discard the prior key version before re-encrypting stored workflow secrets.
2. Increment `ORYNX_SECRETS_KEY_VERSION` and validate secret decryption before removing legacy key material.

## 4. Post-Bootstrap ADMIN Hygiene
- Verify `ORYNX_AUTH_BOOTSTRAP_ENABLED=false` and `ORYNX_AUTH_BOOTSTRAP_PASSWORD=` (blank) after initial ADMIN provisioning.
- Run `scripts/ops/validate-env.ps1` to confirm bootstrap is disabled and no placeholder secrets remain.
