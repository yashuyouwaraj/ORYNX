-- Phase 3.2: Processing leases and claim-generation fencing for memory_vector_outbox.
-- Additive only. Enables crash recovery of abandoned PROCESSING rows without
-- JVM-local timers or in-memory state.
--
-- Rollback assessment:
--   Safe reverse drops the lease index and nullable/defaulted lease columns:
--     DROP INDEX IF EXISTS idx_mem_vec_outbox_processing_lease;
--     ALTER TABLE memory_vector_outbox
--       DROP COLUMN IF EXISTS claim_generation,
--       DROP COLUMN IF EXISTS lease_expires_at,
--       DROP COLUMN IF EXISTS claimed_at,
--       DROP COLUMN IF EXISTS claimed_by;

ALTER TABLE memory_vector_outbox
    ADD COLUMN IF NOT EXISTS claimed_by VARCHAR(128),
    ADD COLUMN IF NOT EXISTS claimed_at BIGINT,
    ADD COLUMN IF NOT EXISTS lease_expires_at BIGINT,
    ADD COLUMN IF NOT EXISTS claim_generation BIGINT NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_mem_vec_outbox_processing_lease
    ON memory_vector_outbox (status, lease_expires_at, id)
    WHERE status = 'PROCESSING';
