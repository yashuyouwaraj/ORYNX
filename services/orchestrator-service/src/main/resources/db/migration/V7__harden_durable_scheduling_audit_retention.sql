-- Step 57 Audit Remediation: preserve schedule_executions audit history on schedule deletion
-- and enforce pinned_version_number presence at DB level when version_policy = 'PINNED_VERSION'.

ALTER TABLE schedule_executions
    ALTER COLUMN schedule_id DROP NOT NULL;

ALTER TABLE schedule_executions
    DROP CONSTRAINT IF EXISTS schedule_executions_schedule_id_fkey;

ALTER TABLE schedule_executions
    ADD CONSTRAINT schedule_executions_schedule_id_fkey
        FOREIGN KEY (schedule_id) REFERENCES workflow_schedules(id) ON DELETE SET NULL;

ALTER TABLE workflow_schedules
    ADD CONSTRAINT chk_wf_schedules_pinned_policy
        CHECK (version_policy <> 'PINNED_VERSION' OR pinned_version_number IS NOT NULL);
