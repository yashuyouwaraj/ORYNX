-- Stabilization Workstream A: Durable SCIM users & audit trail (auth-service)
-- Additive migration; existing JWT/RBAC tables untouched.

CREATE TABLE IF NOT EXISTS scim_users (
    id           BIGSERIAL PRIMARY KEY,
    scim_user_id VARCHAR(64)  NOT NULL,
    org_key      VARCHAR(64)  NOT NULL,
    user_name    VARCHAR(255) NOT NULL,
    role         VARCHAR(32)  NOT NULL,
    active       BOOLEAN      NOT NULL DEFAULT TRUE,
    version      BIGINT       NOT NULL DEFAULT 0,
    created_at   BIGINT       NOT NULL,
    updated_at   BIGINT       NOT NULL,
    CONSTRAINT uk_scim_users_id UNIQUE (scim_user_id),
    CONSTRAINT uk_scim_users_org_name UNIQUE (org_key, user_name)
);

CREATE INDEX IF NOT EXISTS idx_scim_users_org_active
    ON scim_users (org_key, active);

CREATE TABLE IF NOT EXISTS scim_audit_events (
    id         BIGSERIAL PRIMARY KEY,
    event_id   VARCHAR(64)  NOT NULL,
    org_key    VARCHAR(64)  NOT NULL,
    action     VARCHAR(40)  NOT NULL,
    target_id  VARCHAR(128),
    outcome    VARCHAR(24)  NOT NULL,
    detail     VARCHAR(500),
    created_at BIGINT       NOT NULL,
    CONSTRAINT uk_scim_audit_event_id UNIQUE (event_id)
);

CREATE INDEX IF NOT EXISTS idx_scim_audit_org_created
    ON scim_audit_events (org_key, created_at DESC);
