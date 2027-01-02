-- Wave 1: Durable Mission & Execution Artifact Storage Metadata
-- PostgreSQL is authoritative for artifact ownership, checksums, and retention.

CREATE TABLE IF NOT EXISTS mission_artifacts (
    id              BIGSERIAL PRIMARY KEY,
    artifact_id     VARCHAR(64)  NOT NULL,
    user_id         BIGINT       NOT NULL,
    org_ref_id      BIGINT,
    mission_id      VARCHAR(128),
    workflow_id     BIGINT,
    execution_id    BIGINT,
    task_key        VARCHAR(128),
    file_name       VARCHAR(255) NOT NULL,
    content_type    VARCHAR(128) NOT NULL,
    size_bytes      BIGINT       NOT NULL,
    sha256_hex      VARCHAR(64)  NOT NULL,
    storage_backend VARCHAR(32)  NOT NULL,
    storage_key     VARCHAR(512) NOT NULL,
    retention_days  INT          NOT NULL DEFAULT 30,
    expires_at      BIGINT,
    metadata_json   TEXT,
    deleted_at      BIGINT,
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_mission_artifacts_aid UNIQUE (artifact_id),
    CONSTRAINT uk_mission_artifacts_storage_key UNIQUE (storage_key),
    CONSTRAINT chk_mission_artifacts_size CHECK (size_bytes >= 0),
    CONSTRAINT chk_mission_artifacts_backend CHECK (storage_backend IN ('LOCAL', 'MINIO')),
    CONSTRAINT chk_mission_artifacts_retention CHECK (retention_days >= 1)
);

CREATE INDEX IF NOT EXISTS idx_mission_artifacts_user_org_created
    ON mission_artifacts (user_id, org_ref_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_mission_artifacts_mission_created
    ON mission_artifacts (mission_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_mission_artifacts_execution
    ON mission_artifacts (execution_id);
