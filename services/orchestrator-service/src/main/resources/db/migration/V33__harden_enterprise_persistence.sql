-- Stabilization Workstream A: Multi-instance optimistic locking, durable notification dedup,
-- and external delivery status tracking. Additive only.

ALTER TABLE billing_subscriptions
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE self_dev_proposals
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE continuous_missions
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE agent_evolution_metrics
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE user_notifications
    ADD COLUMN IF NOT EXISTS external_delivery_status VARCHAR(24) NOT NULL DEFAULT 'NONE';

CREATE UNIQUE INDEX IF NOT EXISTS uk_user_notif_user_dedup
    ON user_notifications (user_id, dedup_key)
    WHERE dedup_key IS NOT NULL;
