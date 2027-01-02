-- Phase 3.9.9: Explicit DEAD_LETTER terminal state, failure classification, and replay timestamps
-- for memory_vector_outbox. Additive only; preserves all existing rows.
--
-- Rollback assessment:
--   Safe reverse drops the dead-letter index, added columns, and restores V2 status check constraint
--   (only after confirming zero DEAD_LETTER rows remain):
--     DROP INDEX IF EXISTS idx_mem_vec_outbox_dead_letter;
--     ALTER TABLE memory_vector_outbox
--       DROP CONSTRAINT IF EXISTS chk_mem_vec_outbox_fail_class,
--       DROP COLUMN IF EXISTS replayed_at,
--       DROP COLUMN IF EXISTS dead_lettered_at,
--       DROP COLUMN IF EXISTS failure_classification;
--     ALTER TABLE memory_vector_outbox DROP CONSTRAINT IF EXISTS chk_mem_vec_outbox_status;
--     ALTER TABLE memory_vector_outbox
--       ADD CONSTRAINT chk_mem_vec_outbox_status
--         CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED'));

ALTER TABLE memory_vector_outbox
    DROP CONSTRAINT IF EXISTS chk_mem_vec_outbox_status;
ALTER TABLE memory_vector_outbox
    ADD CONSTRAINT chk_mem_vec_outbox_status
        CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'DEAD_LETTER'));

ALTER TABLE memory_vector_outbox
    ADD COLUMN IF NOT EXISTS failure_classification VARCHAR(24),
    ADD COLUMN IF NOT EXISTS dead_lettered_at BIGINT,
    ADD COLUMN IF NOT EXISTS replayed_at BIGINT;

ALTER TABLE memory_vector_outbox
    DROP CONSTRAINT IF EXISTS chk_mem_vec_outbox_fail_class;
ALTER TABLE memory_vector_outbox
    ADD CONSTRAINT chk_mem_vec_outbox_fail_class
        CHECK (failure_classification IS NULL OR failure_classification IN ('RETRYABLE', 'NON_RETRYABLE', 'TERMINAL'));

CREATE INDEX IF NOT EXISTS idx_mem_vec_outbox_dead_letter
    ON memory_vector_outbox (user_id, org_ref_id, dead_lettered_at DESC)
    WHERE status = 'DEAD_LETTER';
