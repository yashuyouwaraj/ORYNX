-- WS-2D: Additive lifecycle and optional org-scope hardening for orchestrator-owned user_secrets.
-- Preserves all existing rows, IDs, user_id, secret_key, encrypted_value, iv, key_version,
-- uk_user_secrets_user_key (user_id, secret_key), and idx_user_secrets_user.
-- Backward compatible with execution-service read-only access and Hibernate ddl-auto=validate.
--
-- Rollback assessment:
--   Safe reverse removes only the new nullable metadata columns and partial index;
--   original encrypted secrets remain untouched (lifecycle metadata would be lost):
--     DROP INDEX IF EXISTS idx_user_secrets_org_active;
--     DROP INDEX IF EXISTS idx_user_secrets_expiry_active;
--     ALTER TABLE user_secrets
--       DROP COLUMN IF EXISTS last_used_at,
--       DROP COLUMN IF EXISTS revoked_at,
--       DROP COLUMN IF EXISTS expires_at,
--       DROP COLUMN IF EXISTS org_id;

ALTER TABLE user_secrets ADD COLUMN IF NOT EXISTS org_id BIGINT;
ALTER TABLE user_secrets ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ;
ALTER TABLE user_secrets ADD COLUMN IF NOT EXISTS revoked_at TIMESTAMPTZ;
ALTER TABLE user_secrets ADD COLUMN IF NOT EXISTS last_used_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_user_secrets_org_active
    ON user_secrets (org_id, secret_key)
    WHERE org_id IS NOT NULL AND revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_user_secrets_expiry_active
    ON user_secrets (expires_at)
    WHERE expires_at IS NOT NULL AND revoked_at IS NULL;
