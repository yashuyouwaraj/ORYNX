-- Step 40: Extend execution_events into a durable, append-only workflow lifecycle audit & timeline store.
-- All changes are strictly additive and idempotent for zero-downtime compatibility.

ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS execution_id BIGINT;
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS event_type VARCHAR(64);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS event_category VARCHAR(32);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS source_service VARCHAR(64);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS actor_type VARCHAR(32);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS actor_id VARCHAR(128);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS previous_state VARCHAR(64);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS new_state VARCHAR(64);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS outcome VARCHAR(32);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(128);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS causation_id VARCHAR(128);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS attempt_number INTEGER;
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS error_code VARCHAR(64);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS message VARCHAR(512);
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS metadata_json TEXT;
ALTER TABLE execution_events ADD COLUMN IF NOT EXISTS schema_version INTEGER NOT NULL DEFAULT 1;

CREATE INDEX IF NOT EXISTS idx_execution_events_wf_type
    ON execution_events (workflow_id, event_type, timestamp DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_execution_events_wf_cat
    ON execution_events (workflow_id, event_category, timestamp DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_execution_events_wf_exec
    ON execution_events (workflow_id, execution_id, timestamp DESC, id DESC);

CREATE UNIQUE INDEX IF NOT EXISTS uq_execution_events_wf_event_id
    ON execution_events (workflow_id, event_id)
    WHERE workflow_id IS NOT NULL AND event_id IS NOT NULL;

-- Append-only immutability guard: recorded workflow events cannot be updated.
CREATE OR REPLACE FUNCTION prevent_execution_events_update()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'execution_events is append-only; updates are prohibited (id=%)', OLD.id;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_execution_events_no_update ON execution_events;
CREATE TRIGGER trg_execution_events_no_update
    BEFORE UPDATE ON execution_events
    FOR EACH ROW
    EXECUTE FUNCTION prevent_execution_events_update();
