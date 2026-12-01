-- Step 56: Track pinned workflow version identity on execution coordination records

ALTER TABLE workflow_execution_coordination
    ADD COLUMN IF NOT EXISTS version_id BIGINT;

ALTER TABLE workflow_execution_coordination
    ADD COLUMN IF NOT EXISTS version_number INTEGER;
