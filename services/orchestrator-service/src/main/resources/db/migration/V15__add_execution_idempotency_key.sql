-- Phase 1 Slice 1A-1: HTTP Execution Idempotency (orchestrator-service)

ALTER TABLE workflow_executions
    ADD COLUMN IF NOT EXISTS user_id BIGINT;

ALTER TABLE workflow_executions
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);

CREATE UNIQUE INDEX IF NOT EXISTS uk_workflow_executions_wf_user_idem_key
    ON workflow_executions (workflow_id, user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL AND user_id IS NOT NULL;
