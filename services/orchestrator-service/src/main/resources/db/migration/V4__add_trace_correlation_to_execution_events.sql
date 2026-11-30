-- Step 41: Add distributed trace correlation columns to execution_events.
-- Strictly additive and idempotent for zero-downtime compatibility.

ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS trace_id VARCHAR(32);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS span_id VARCHAR(16);

CREATE INDEX IF NOT EXISTS idx_execution_events_trace_id
    ON execution_events (trace_id)
    WHERE trace_id IS NOT NULL;
