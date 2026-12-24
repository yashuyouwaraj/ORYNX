-- Phase 5B: Expand agent_messages.message_type CHECK constraint to support
-- structured multi-agent delegation lifecycle alongside existing HANDOFF messages.
-- Additive and backward-compatible with all existing rows.

ALTER TABLE agent_messages
    DROP CONSTRAINT IF EXISTS chk_agent_messages_type;

ALTER TABLE agent_messages
    ADD CONSTRAINT chk_agent_messages_type
    CHECK (message_type IN (
        'HANDOFF',
        'DELEGATE',
        'ACCEPT',
        'REJECT',
        'CONTEXT_HANDOFF',
        'RESULT_HANDOFF',
        'CLARIFY',
        'STATUS',
        'ESCALATE',
        'CANCEL'
    ));
