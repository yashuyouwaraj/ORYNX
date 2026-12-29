-- Phase 2: Authoritative Multi-Organization Ownership for Workflows & Missions.
-- Additive only. Does NOT speculate or arbitrarily backfill historical rows.
-- Ambiguous historical records stay org_ref_id = NULL and retain legacy fail-closed
-- governance semantics (single-active-org fallback; multi-org DENY_AMBIGUOUS_ORG).
--
-- Rollback assessment:
--   Safe reverse drops triggers, indexes, and nullable org_ref_id columns
--   (would discard newly assigned organization ownership metadata):
--     DROP TRIGGER IF EXISTS trg_workflows_org_ref_immutable ON workflows;
--     DROP TRIGGER IF EXISTS trg_missions_org_ref_immutable ON missions;
--     DROP FUNCTION IF EXISTS prevent_org_ref_id_mutation();
--     DROP INDEX IF EXISTS idx_workflows_org_user_id;
--     DROP INDEX IF EXISTS idx_workflows_org_status_id;
--     DROP INDEX IF EXISTS idx_missions_org_user_state;
--     ALTER TABLE workflows DROP COLUMN IF EXISTS org_ref_id;
--     ALTER TABLE missions DROP COLUMN IF EXISTS org_ref_id;

ALTER TABLE workflows
    ADD COLUMN IF NOT EXISTS org_ref_id BIGINT REFERENCES enterprise_organizations(id) ON DELETE RESTRICT;

ALTER TABLE missions
    ADD COLUMN IF NOT EXISTS org_ref_id BIGINT REFERENCES enterprise_organizations(id) ON DELETE RESTRICT;

CREATE INDEX IF NOT EXISTS idx_workflows_org_user_id
    ON workflows (org_ref_id, user_id, id)
    WHERE org_ref_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_workflows_org_status_id
    ON workflows (org_ref_id, status, id)
    WHERE org_ref_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_missions_org_user_state
    ON missions (org_ref_id, user_id, state, id)
    WHERE org_ref_id IS NOT NULL;

CREATE OR REPLACE FUNCTION prevent_org_ref_id_mutation()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.org_ref_id IS NOT NULL AND NEW.org_ref_id IS DISTINCT FROM OLD.org_ref_id THEN
        RAISE EXCEPTION 'org_ref_id is immutable once assigned (table=%, id=%, old=%, new=%)',
            TG_TABLE_NAME, OLD.id, OLD.org_ref_id, NEW.org_ref_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_workflows_org_ref_immutable ON workflows;
CREATE TRIGGER trg_workflows_org_ref_immutable
    BEFORE UPDATE OF org_ref_id ON workflows
    FOR EACH ROW
    EXECUTE FUNCTION prevent_org_ref_id_mutation();

DROP TRIGGER IF EXISTS trg_missions_org_ref_immutable ON missions;
CREATE TRIGGER trg_missions_org_ref_immutable
    BEFORE UPDATE OF org_ref_id ON missions
    FOR EACH ROW
    EXECUTE FUNCTION prevent_org_ref_id_mutation();
