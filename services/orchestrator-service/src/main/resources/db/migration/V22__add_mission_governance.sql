-- Phase 4B: Durable Mission Governance, Plan Versioning, Approvals & Audit Persistence
-- Additive only, safe on populated DBs. Hibernate ddl-auto remains validate.

CREATE TABLE IF NOT EXISTS missions (
    id BIGSERIAL PRIMARY KEY,
    mission_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    workflow_id BIGINT,
    state VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
    current_plan_version INTEGER NOT NULL DEFAULT 0,
    executing_plan_version INTEGER,
    generation BIGINT NOT NULL DEFAULT 1,
    version BIGINT NOT NULL DEFAULT 0,
    last_reason TEXT,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT uk_missions_mission_id UNIQUE (mission_id),
    CONSTRAINT chk_missions_state CHECK (state IN (
        'DRAFT', 'PLANNED', 'AWAITING_APPROVAL', 'APPROVED', 'PROVISIONING',
        'READY', 'RUNNING', 'PAUSED', 'BLOCKED', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'
    ))
);

CREATE INDEX IF NOT EXISTS idx_missions_user_state
    ON missions (user_id, state, id);

CREATE TABLE IF NOT EXISTS mission_plan_versions (
    id BIGSERIAL PRIMARY KEY,
    mission_ref_id BIGINT NOT NULL REFERENCES missions(id) ON DELETE CASCADE,
    mission_id VARCHAR(64) NOT NULL,
    workflow_id BIGINT,
    version_number INTEGER NOT NULL,
    plan_json TEXT NOT NULL,
    plan_hash VARCHAR(64) NOT NULL,
    reason TEXT,
    created_by_user_id BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    approved BOOLEAN NOT NULL DEFAULT FALSE,
    approved_by_user_id BIGINT,
    approved_at BIGINT,
    rolled_back BOOLEAN NOT NULL DEFAULT FALSE,
    source_version INTEGER,
    CONSTRAINT uk_mission_plan_ver_num UNIQUE (mission_ref_id, version_number)
);

CREATE INDEX IF NOT EXISTS idx_mission_plan_ver_mission
    ON mission_plan_versions (mission_id, version_number);

CREATE TABLE IF NOT EXISTS mission_approvals (
    id BIGSERIAL PRIMARY KEY,
    approval_id VARCHAR(64) NOT NULL,
    mission_ref_id BIGINT NOT NULL REFERENCES missions(id) ON DELETE CASCADE,
    tenant_id BIGINT NOT NULL,
    mission_id VARCHAR(64) NOT NULL,
    workflow_id BIGINT,
    plan_version INTEGER NOT NULL,
    task_key VARCHAR(64) NOT NULL,
    operation VARCHAR(64) NOT NULL,
    action_hash VARCHAR(64) NOT NULL,
    approved_by_user_id BIGINT NOT NULL,
    approved_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT uk_mission_approvals_aid UNIQUE (approval_id)
);

CREATE INDEX IF NOT EXISTS idx_mission_approvals_lookup
    ON mission_approvals (tenant_id, mission_id, task_key, plan_version);

CREATE TABLE IF NOT EXISTS mission_audit_events (
    id BIGSERIAL PRIMARY KEY,
    event_id VARCHAR(64) NOT NULL,
    mission_ref_id BIGINT NOT NULL REFERENCES missions(id) ON DELETE CASCADE,
    tenant_id BIGINT NOT NULL,
    mission_id VARCHAR(64) NOT NULL,
    workflow_id BIGINT,
    plan_version INTEGER NOT NULL,
    actor VARCHAR(128) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    from_state VARCHAR(32),
    to_state VARCHAR(32),
    reason TEXT,
    correlation_id VARCHAR(128),
    created_at BIGINT NOT NULL,
    CONSTRAINT uk_mission_audit_event_id UNIQUE (event_id)
);

CREATE INDEX IF NOT EXISTS idx_mission_audit_mission_ts
    ON mission_audit_events (tenant_id, mission_id, created_at, id);
