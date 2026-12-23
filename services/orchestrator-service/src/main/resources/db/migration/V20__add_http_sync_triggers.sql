-- Phase 1 Slice: Synchronous HTTP Request/Response Triggers (orchestrator-service)
-- Additive only, safe on populated DBs

CREATE TABLE IF NOT EXISTS http_sync_triggers (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    workflow_id BIGINT NOT NULL,
    trigger_key VARCHAR(64) NOT NULL,
    name VARCHAR(120) NOT NULL,
    http_method VARCHAR(10) NOT NULL DEFAULT 'POST',
    auth_mode VARCHAR(16) NOT NULL DEFAULT 'JWT',
    encrypted_api_key TEXT,
    api_key_iv VARCHAR(64),
    api_key_key_version INTEGER,
    response_status INTEGER NOT NULL DEFAULT 200,
    response_timeout_ms INTEGER NOT NULL DEFAULT 15000,
    max_concurrent INTEGER NOT NULL DEFAULT 10,
    response_headers_json TEXT,
    response_field_path VARCHAR(128),
    required_fields_json TEXT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT uk_http_sync_triggers_key UNIQUE (trigger_key),
    CONSTRAINT chk_http_sync_method CHECK (http_method IN ('GET', 'POST', 'PUT', 'PATCH')),
    CONSTRAINT chk_http_sync_auth_mode CHECK (auth_mode IN ('JWT', 'API_KEY')),
    CONSTRAINT chk_http_sync_status CHECK (response_status BETWEEN 200 AND 299),
    CONSTRAINT chk_http_sync_timeout CHECK (response_timeout_ms BETWEEN 1000 AND 60000),
    CONSTRAINT chk_http_sync_max_concurrent CHECK (max_concurrent BETWEEN 1 AND 50)
);

CREATE INDEX IF NOT EXISTS idx_http_sync_triggers_user
    ON http_sync_triggers (user_id, id);

CREATE INDEX IF NOT EXISTS idx_http_sync_triggers_workflow
    ON http_sync_triggers (workflow_id);
