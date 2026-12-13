-- Phase 1 Slice 1C: Trigger Dispatch Durability and Provenance (orchestrator-service)
-- Additive only, safe on populated DBs

-- 1) webhook_deliveries: add durability columns, CLAIMED status, attempts, lease, indexes
ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS payload_json TEXT;

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS attempt_count INTEGER NOT NULL DEFAULT 0;

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS max_attempts INTEGER NOT NULL DEFAULT 5;

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS locked_by VARCHAR(128);

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS locked_until TIMESTAMPTZ;

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS dispatched_at TIMESTAMPTZ;

ALTER TABLE webhook_deliveries
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

-- Update CHECK constraint to include CLAIMED
ALTER TABLE webhook_deliveries
    DROP CONSTRAINT IF EXISTS chk_webhook_delivery_status;

ALTER TABLE webhook_deliveries
    ADD CONSTRAINT chk_webhook_delivery_status CHECK (status IN ('ACCEPTED', 'CLAIMED', 'DISPATCHED', 'DUPLICATE', 'FAILED', 'REJECTED'));

-- Add attempt bounds constraint
ALTER TABLE webhook_deliveries
    ADD CONSTRAINT chk_webhook_delivery_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1);

-- Partial index for active polling (ACCEPTED and CLAIMED rows awaiting dispatch)
CREATE INDEX IF NOT EXISTS idx_webhook_deliveries_active_poll
    ON webhook_deliveries (status, next_attempt_at, id)
    WHERE status IN ('ACCEPTED', 'CLAIMED');

-- 2) schedule_executions: add dispatch lease, claim token, attempts for orphan recovery
ALTER TABLE schedule_executions
    ADD COLUMN IF NOT EXISTS dispatch_lease_until BIGINT;   -- epoch millis, nullable for legacy rows

ALTER TABLE schedule_executions
    ADD COLUMN IF NOT EXISTS dispatch_claim_token VARCHAR(64);

ALTER TABLE schedule_executions
    ADD COLUMN IF NOT EXISTS attempt_count INTEGER NOT NULL DEFAULT 0;

ALTER TABLE schedule_executions
    ADD COLUMN IF NOT EXISTS max_attempts INTEGER NOT NULL DEFAULT 5;

-- Add attempt bounds constraint
ALTER TABLE schedule_executions
    ADD CONSTRAINT chk_sched_exec_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1);

-- Partial index for claimed lease recovery
CREATE INDEX IF NOT EXISTS idx_sched_exec_lease
    ON schedule_executions (dispatch_status, dispatch_lease_until, id)
    WHERE dispatch_status = 'CLAIMED';
