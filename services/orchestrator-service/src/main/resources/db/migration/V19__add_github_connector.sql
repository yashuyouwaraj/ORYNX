-- Phase 2: Shared Connector Architecture & Native App Connectors
-- Additive only, safe on populated DBs. Keeps filename V19__add_github_connector.sql.

-- 1) connector_connections: provider-scoped, owner-scoped connections with encrypted credentials
CREATE TABLE IF NOT EXISTS connector_connections (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    provider VARCHAR(32) NOT NULL,
    display_name VARCHAR(160) NOT NULL,
    external_account_id VARCHAR(160) NOT NULL,
    auth_type VARCHAR(32) NOT NULL,
    scopes TEXT NOT NULL DEFAULT '[]',
    credentials_ciphertext TEXT NOT NULL,
    credentials_iv VARCHAR(64) NOT NULL,
    credentials_key_version INTEGER NOT NULL DEFAULT 1,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    token_expires_at TIMESTAMPTZ,
    last_refreshed_at TIMESTAMPTZ,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_connector_conn_user_prov_ext UNIQUE (user_id, provider, external_account_id),
    CONSTRAINT chk_connector_conn_provider CHECK (provider IN ('GITHUB', 'GMAIL', 'GOOGLE_SHEETS', 'GOOGLE_DRIVE', 'SLACK')),
    CONSTRAINT chk_connector_conn_auth_type CHECK (auth_type IN ('GITHUB_APP', 'OAUTH2', 'SIGNING_SECRET', 'BOT_TOKEN')),
    CONSTRAINT chk_connector_conn_status CHECK (status IN ('ACTIVE', 'EXPIRED', 'REVOKED', 'ERROR'))
);

-- 2) connector_subscriptions: trigger subscriptions bound to a connection and target workflow
CREATE TABLE IF NOT EXISTS connector_subscriptions (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    connection_id BIGINT NOT NULL REFERENCES connector_connections(id) ON DELETE CASCADE,
    workflow_id BIGINT NOT NULL REFERENCES workflows(id) ON DELETE CASCADE,
    provider VARCHAR(32) NOT NULL,
    subscription_key VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    config_json TEXT NOT NULL DEFAULT '{}',
    signing_secret_ciphertext TEXT,
    signing_secret_iv VARCHAR(64),
    signing_secret_key_version INTEGER,
    external_subscription_id VARCHAR(160),
    poll_cursor_json TEXT NOT NULL DEFAULT '{}',
    poll_interval_seconds INTEGER NOT NULL DEFAULT 60,
    next_poll_at TIMESTAMPTZ,
    poll_locked_by VARCHAR(128),
    poll_locked_until TIMESTAMPTZ,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_connector_sub_key UNIQUE (subscription_key),
    CONSTRAINT chk_connector_sub_provider CHECK (provider IN ('GITHUB', 'GMAIL', 'GOOGLE_SHEETS', 'GOOGLE_DRIVE', 'SLACK')),
    CONSTRAINT chk_connector_sub_status CHECK (status IN ('ACTIVE', 'PAUSED', 'DISABLED', 'ERROR')),
    CONSTRAINT chk_connector_sub_poll_interval CHECK (poll_interval_seconds >= 15)
);

-- 3) connector_deliveries: durable event acceptance, lease-based claim/fencing, retries & idempotency
CREATE TABLE IF NOT EXISTS connector_deliveries (
    id BIGSERIAL PRIMARY KEY,
    subscription_id BIGINT NOT NULL REFERENCES connector_subscriptions(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL,
    provider VARCHAR(32) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    external_event_id VARCHAR(192) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'ACCEPTED',
    normalized_payload_json TEXT NOT NULL,
    execution_id BIGINT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    locked_by VARCHAR(128),
    locked_until TIMESTAMPTZ,
    failure_reason VARCHAR(500),
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    dispatched_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_connector_delivery_idemp UNIQUE (subscription_id, external_event_id),
    CONSTRAINT chk_connector_delivery_status CHECK (status IN ('ACCEPTED', 'CLAIMED', 'DISPATCHED', 'FAILED')),
    CONSTRAINT chk_connector_delivery_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)
);

-- 4) Indexes for owner-scoped queries, polling coordination, and durable delivery recovery
CREATE INDEX IF NOT EXISTS idx_connector_connections_user
    ON connector_connections(user_id, provider);

CREATE INDEX IF NOT EXISTS idx_connector_subs_user
    ON connector_subscriptions(user_id, provider);

CREATE INDEX IF NOT EXISTS idx_connector_subs_workflow
    ON connector_subscriptions(workflow_id);

CREATE INDEX IF NOT EXISTS idx_connector_subs_poll
    ON connector_subscriptions(enabled, status, next_poll_at)
    WHERE enabled = TRUE AND status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_connector_deliveries_sub
    ON connector_deliveries(subscription_id, received_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_connector_deliveries_active_poll
    ON connector_deliveries(status, next_attempt_at, id)
    WHERE status IN ('ACCEPTED', 'CLAIMED');
