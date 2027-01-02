-- Wave 2: Capabilities -> Skills -> Tools -> Runtimes, Plugins & Marketplace
-- Additive Flyway migration preserving existing capabilities (V9/V25).

CREATE TABLE IF NOT EXISTS capability_skills (
    id                          BIGSERIAL PRIMARY KEY,
    skill_key                   VARCHAR(64)  NOT NULL,
    capability_key              VARCHAR(64)  NOT NULL,
    version                     VARCHAR(32)  NOT NULL,
    display_name                VARCHAR(120) NOT NULL,
    tool_key                    VARCHAR(64)  NOT NULL,
    required_runtime_capability VARCHAR(64)  NOT NULL,
    preferred_runtime_type      VARCHAR(32),
    risk_level                  VARCHAR(16)  NOT NULL DEFAULT 'LOW',
    status                      VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    metadata_json               TEXT,
    created_at                  BIGINT       NOT NULL,
    updated_at                  BIGINT       NOT NULL,
    CONSTRAINT uk_cap_skills_key_ver UNIQUE (skill_key, version),
    CONSTRAINT chk_cap_skills_risk CHECK (risk_level IN ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    CONSTRAINT chk_cap_skills_status CHECK (status IN ('ACTIVE', 'DEPRECATED', 'DISABLED'))
);

CREATE INDEX IF NOT EXISTS idx_cap_skills_capability_status
    ON capability_skills (capability_key, status);

CREATE TABLE IF NOT EXISTS plugins (
    id                    BIGSERIAL PRIMARY KEY,
    plugin_key            VARCHAR(64)   NOT NULL,
    version               VARCHAR(32)   NOT NULL,
    org_ref_id            BIGINT,
    display_name          VARCHAR(120)  NOT NULL,
    description           VARCHAR(1000),
    visibility            VARCHAR(24)   NOT NULL,
    trust_tier            VARCHAR(24)   NOT NULL,
    required_runtime_type VARCHAR(32),
    permissions_json      TEXT          NOT NULL,
    capabilities_json     TEXT          NOT NULL,
    manifest_json         TEXT          NOT NULL,
    manifest_sha256       VARCHAR(64)   NOT NULL,
    status                VARCHAR(24)   NOT NULL DEFAULT 'ACTIVE',
    created_by_user_id    BIGINT        NOT NULL,
    created_at            BIGINT        NOT NULL,
    updated_at            BIGINT        NOT NULL,
    CONSTRAINT uk_plugins_key_ver UNIQUE (plugin_key, version),
    CONSTRAINT chk_plugins_visibility CHECK (visibility IN ('PUBLIC', 'ORG_PRIVATE')),
    CONSTRAINT chk_plugins_trust CHECK (trust_tier IN ('VERIFIED', 'ORG_PRIVATE', 'UNTRUSTED')),
    CONSTRAINT chk_plugins_status CHECK (status IN ('REGISTERED', 'ACTIVE', 'DISABLED', 'REVOKED'))
);

CREATE INDEX IF NOT EXISTS idx_plugins_visibility_status
    ON plugins (visibility, status, plugin_key);

CREATE INDEX IF NOT EXISTS idx_plugins_org_ref
    ON plugins (org_ref_id);

CREATE TABLE IF NOT EXISTS plugin_installations (
    id                          BIGSERIAL PRIMARY KEY,
    plugin_id                   BIGINT      NOT NULL REFERENCES plugins (id),
    plugin_key                  VARCHAR(64) NOT NULL,
    plugin_version              VARCHAR(32) NOT NULL,
    user_id                     BIGINT      NOT NULL,
    org_ref_id                  BIGINT,
    status                      VARCHAR(24) NOT NULL DEFAULT 'INSTALLED',
    external_actions_authorized BOOLEAN     NOT NULL DEFAULT FALSE,
    config_json                 TEXT,
    installed_at                BIGINT      NOT NULL,
    updated_at                  BIGINT      NOT NULL,
    CONSTRAINT chk_plugin_inst_status CHECK (status IN ('INSTALLED', 'ACTIVE', 'DISABLED', 'UNINSTALLED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_plugin_inst_scope
    ON plugin_installations (plugin_key, user_id, COALESCE(org_ref_id, 0));

CREATE TABLE IF NOT EXISTS plugin_audit_events (
    id             BIGSERIAL PRIMARY KEY,
    event_id       VARCHAR(64)  NOT NULL,
    plugin_key     VARCHAR(64)  NOT NULL,
    plugin_version VARCHAR(32),
    user_id        BIGINT       NOT NULL,
    org_ref_id     BIGINT,
    action         VARCHAR(40)  NOT NULL,
    outcome        VARCHAR(24)  NOT NULL,
    detail         VARCHAR(500),
    created_at     BIGINT       NOT NULL,
    CONSTRAINT uk_plugin_audit_event_id UNIQUE (event_id)
);

CREATE INDEX IF NOT EXISTS idx_plugin_audit_key_created
    ON plugin_audit_events (plugin_key, created_at DESC);
