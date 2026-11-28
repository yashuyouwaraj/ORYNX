# Runbook: Deployment & Startup Verification

## 1. Pre-Flight Environment Validation
Before starting OrynX, validate `.env` without printing secrets:
```powershell
.\scripts\ops\validate-env.ps1 -File .env
# Or on Linux/macOS:
bash scripts/ops/validate-env.sh --file .env
```
If enabling `--profile observability`, add `-ObservabilityProfile` / `--profile observability`.

## 2. Compose Configuration Validation
```bash
docker compose config -q
docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml config -q
```

## 3. Starting Services
- Single execution instance: `docker compose up -d --build`
- Multi-instance execution plane: `docker compose -f docker-compose.yml -f docker-compose.multi-execution.yml up -d --build`
- With observability stack: `docker compose --profile observability up -d`

## 4. Health & Smoke Verification
1. Check container health: `docker compose ps`
2. Verify Gateway readiness: `curl -sf http://localhost:8080/actuator/health/readiness`
3. Run non-destructive smoke suite (explicit `-AllowLocalhost` required when targeting a local dev stack):
   ```powershell
   .\scripts\smoke\smoke-test.ps1 -GatewayUrl http://localhost:8080 -TimeoutSeconds 60 -AllowLocalhost
   ```

## 5. Startup Failure Troubleshooting
- **Service exits immediately with `JWT_SECRET` error**: Ensure `JWT_SECRET` is >= 32 UTF-8 bytes.
- **`auth-service` fails startup when bootstrap enabled**: Check whether `ORYNX_AUTH_BOOTSTRAP_EMAIL` violates password policy or collides with an existing `USER` account (silent elevation is blocked by design).
- **Flyway invariant failure**: Inspect `docker compose logs <service>` for `SchemaInvariantVerifier` output; do NOT reset production volumes.
