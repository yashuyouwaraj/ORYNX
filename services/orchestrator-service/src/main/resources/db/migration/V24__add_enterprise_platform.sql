-- Phase 8: Enterprise Platform & Ecosystem (additive, service-owned schema)
-- Organizations, workspaces, RBAC memberships, AI governance policies,
-- idempotent usage metering, and enterprise audit trail.

CREATE TABLE IF NOT EXISTS enterprise_organizations (
    id              BIGSERIAL PRIMARY KEY,
    org_key         VARCHAR(64)  NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    owner_user_id   BIGINT       NOT NULL,
    status          VARCHAR(32)  NOT NULL DEFAULT 'ACTIVE',
    version         BIGINT       NOT NULL DEFAULT 0,
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_ent_org_key UNIQUE (org_key),
    CONSTRAINT chk_ent_org_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE TABLE IF NOT EXISTS enterprise_workspaces (
    id              BIGSERIAL PRIMARY KEY,
    org_ref_id      BIGINT       NOT NULL REFERENCES enterprise_organizations(id) ON DELETE CASCADE,
    workspace_key   VARCHAR(64)  NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    status          VARCHAR(32)  NOT NULL DEFAULT 'ACTIVE',
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_ent_ws_org_key UNIQUE (org_ref_id, workspace_key),
    CONSTRAINT chk_ent_ws_status CHECK (status IN ('ACTIVE', 'ARCHIVED'))
);

CREATE TABLE IF NOT EXISTS enterprise_memberships (
    id              BIGSERIAL PRIMARY KEY,
    org_ref_id      BIGINT       NOT NULL REFERENCES enterprise_organizations(id) ON DELETE CASCADE,
    user_id         BIGINT       NOT NULL,
    role            VARCHAR(32)  NOT NULL,
    status          VARCHAR(32)  NOT NULL DEFAULT 'ACTIVE',
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_ent_member_org_user UNIQUE (org_ref_id, user_id),
    CONSTRAINT chk_ent_member_status CHECK (status IN ('ACTIVE', 'INVITED', 'REVOKED')),
    CONSTRAINT chk_ent_member_role CHECK (role IN (
        'PLATFORM_ADMIN', 'ORGANIZATION_OWNER', 'ORGANIZATION_ADMIN', 'WORKSPACE_ADMIN',
        'SECURITY_ADMIN', 'BILLING_ADMIN', 'MISSION_MANAGER', 'AGENT_OPERATOR',
        'APPROVER', 'AUDITOR', 'MEMBER', 'VIEWER'
    ))
);
CREATE INDEX IF NOT EXISTS idx_ent_member_user ON enterprise_memberships (user_id, status);

CREATE TABLE IF NOT EXISTS enterprise_policies (
    id                               BIGSERIAL PRIMARY KEY,
    org_ref_id                       BIGINT       NOT NULL REFERENCES enterprise_organizations(id) ON DELETE CASCADE,
    allowed_providers_json           TEXT         NOT NULL DEFAULT '["nvidia"]',
    allowed_models_json              TEXT         NOT NULL DEFAULT '[]',
    max_context_tokens               INTEGER      NOT NULL DEFAULT 32768,
    daily_token_budget               BIGINT       NOT NULL DEFAULT 1000000,
    require_approval_external_comms  BOOLEAN      NOT NULL DEFAULT TRUE,
    require_approval_prod_deploy     BOOLEAN      NOT NULL DEFAULT TRUE,
    version                          BIGINT       NOT NULL DEFAULT 0,
    updated_at                       BIGINT       NOT NULL,
    CONSTRAINT uk_ent_policy_org UNIQUE (org_ref_id)
);

CREATE TABLE IF NOT EXISTS enterprise_usage_records (
    id                  BIGSERIAL PRIMARY KEY,
    idempotency_key     VARCHAR(255) NOT NULL,
    org_ref_id          BIGINT       NOT NULL REFERENCES enterprise_organizations(id) ON DELETE CASCADE,
    workspace_key       VARCHAR(64),
    user_id             BIGINT       NOT NULL,
    source_type         VARCHAR(32)  NOT NULL,
    provider            VARCHAR(64),
    model_id            VARCHAR(128),
    prompt_tokens       INTEGER,
    completion_tokens   INTEGER,
    estimated_cost_usd  DOUBLE PRECISION,
    failed              BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at          BIGINT       NOT NULL,
    CONSTRAINT uk_ent_usage_idem UNIQUE (idempotency_key)
);
CREATE INDEX IF NOT EXISTS idx_ent_usage_org_created ON enterprise_usage_records (org_ref_id, created_at DESC);

CREATE TABLE IF NOT EXISTS enterprise_audit_events (
    id              BIGSERIAL PRIMARY KEY,
    org_ref_id      BIGINT       NOT NULL REFERENCES enterprise_organizations(id) ON DELETE CASCADE,
    user_id         BIGINT       NOT NULL,
    actor_role      VARCHAR(32),
    action          VARCHAR(64)  NOT NULL,
    resource_type   VARCHAR(64)  NOT NULL,
    resource_id     VARCHAR(128),
    outcome         VARCHAR(32)  NOT NULL,
    policy_decision VARCHAR(64),
    correlation_id  VARCHAR(128),
    details_json    TEXT,
    created_at      BIGINT       NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ent_audit_org_created ON enterprise_audit_events (org_ref_id, created_at DESC);
