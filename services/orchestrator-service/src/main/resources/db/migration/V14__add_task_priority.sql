-- Add durable task priority support (LOW, NORMAL, HIGH, CRITICAL)
-- Defaults existing and omitted task priorities to NORMAL.

ALTER TABLE workflow_tasks
    ADD COLUMN IF NOT EXISTS priority VARCHAR(16) NOT NULL DEFAULT 'NORMAL';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'chk_workflow_tasks_priority'
    ) THEN
        ALTER TABLE workflow_tasks
            ADD CONSTRAINT chk_workflow_tasks_priority
            CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'CRITICAL'));
    END IF;
END $$;

ALTER TABLE workflow_execution_tasks
    ADD COLUMN IF NOT EXISTS priority VARCHAR(16) NOT NULL DEFAULT 'NORMAL';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'chk_wf_exec_tasks_priority'
    ) THEN
        ALTER TABLE workflow_execution_tasks
            ADD CONSTRAINT chk_wf_exec_tasks_priority
            CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'CRITICAL'));
    END IF;
END $$;
