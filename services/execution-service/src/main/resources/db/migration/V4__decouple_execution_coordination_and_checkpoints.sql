-- Step 58: Decouple execution coordination & task checkpoints from workflow_id to execution_id

ALTER TABLE workflow_execution_coordination
    ADD COLUMN IF NOT EXISTS execution_id BIGINT;

ALTER TABLE workflow_execution_coordination
    ADD COLUMN IF NOT EXISTS input_json TEXT;

UPDATE workflow_execution_coordination
SET execution_id = COALESCE(
    CASE
        WHEN payload_json ~ '"executionId"[[:space:]]*:[[:space:]]*[0-9]+'
        THEN (regexp_match(payload_json, '"executionId"[[:space:]]*:[[:space:]]*([0-9]+)'))[1]::bigint
        ELSE NULL
    END,
    workflow_id
)
WHERE execution_id IS NULL;

ALTER TABLE workflow_execution_coordination
    ALTER COLUMN execution_id SET NOT NULL;

ALTER TABLE workflow_execution_coordination
    DROP CONSTRAINT IF EXISTS workflow_execution_coordination_pkey;

ALTER TABLE workflow_execution_coordination
    ADD CONSTRAINT workflow_execution_coordination_pkey PRIMARY KEY (execution_id);

CREATE INDEX IF NOT EXISTS idx_exec_coord_wf_id
    ON workflow_execution_coordination (workflow_id);

ALTER TABLE workflow_task_checkpoints
    ADD COLUMN IF NOT EXISTS execution_id BIGINT;

UPDATE workflow_task_checkpoints cp
SET execution_id = COALESCE(
    (SELECT c.execution_id FROM workflow_execution_coordination c WHERE c.workflow_id = cp.workflow_id LIMIT 1),
    cp.workflow_id
)
WHERE cp.execution_id IS NULL;

ALTER TABLE workflow_task_checkpoints
    ALTER COLUMN execution_id SET NOT NULL;

ALTER TABLE workflow_task_checkpoints
    DROP CONSTRAINT IF EXISTS uk_wf_task_checkpoint;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint c
        JOIN pg_class t ON c.conrelid = t.oid
        WHERE t.relname = 'workflow_task_checkpoints'
          AND c.conname = 'uk_exec_task_checkpoint'
    ) THEN
        ALTER TABLE workflow_task_checkpoints
            ADD CONSTRAINT uk_exec_task_checkpoint UNIQUE (execution_id, task_key);
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_exec_task_cp_exec
    ON workflow_task_checkpoints (execution_id);

CREATE INDEX IF NOT EXISTS idx_exec_task_cp_exec_status
    ON workflow_task_checkpoints (execution_id, status);
