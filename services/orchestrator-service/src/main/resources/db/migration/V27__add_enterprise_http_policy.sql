-- WS-3G: Additive HTTP_CALL enterprise governance columns on enterprise_policies.
-- Preserves all existing policies, approvals, and audit records with safe fail-closed defaults:
-- mutating HTTP operations (POST/PUT/PATCH/DELETE) require human approval by default;
-- default allowed port is 443.
--
-- Rollback assessment:
--   Safe reverse drops only the new HTTP policy columns; original policy rows remain intact
--   (HTTP policy configuration would be lost):
--     ALTER TABLE enterprise_policies
--       DROP COLUMN IF EXISTS http_approval_exempt_domains_json,
--       DROP COLUMN IF EXISTS http_require_approval_mutating,
--       DROP COLUMN IF EXISTS http_allowed_methods_json,
--       DROP COLUMN IF EXISTS http_allowed_ports_json,
--       DROP COLUMN IF EXISTS http_blocked_domains_json,
--       DROP COLUMN IF EXISTS http_allowed_domains_json;

ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_allowed_domains_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_blocked_domains_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_allowed_ports_json TEXT NOT NULL DEFAULT '[443]';
ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_allowed_methods_json TEXT NOT NULL DEFAULT '["GET","HEAD","OPTIONS","POST","PUT","PATCH","DELETE"]';
ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_require_approval_mutating BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE enterprise_policies ADD COLUMN IF NOT EXISTS http_approval_exempt_domains_json TEXT NOT NULL DEFAULT '[]';
