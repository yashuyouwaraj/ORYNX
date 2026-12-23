-- Phase 2: Microsoft 365 (OneDrive & Excel) connector support (orchestrator-service)
-- Additive only: widens provider CHECK constraints on connector tables.

ALTER TABLE connector_connections
    DROP CONSTRAINT IF EXISTS chk_connector_conn_provider;

ALTER TABLE connector_connections
    ADD CONSTRAINT chk_connector_conn_provider
    CHECK (provider IN ('GITHUB', 'GMAIL', 'GOOGLE_SHEETS', 'GOOGLE_DRIVE', 'SLACK', 'MICROSOFT_ONEDRIVE'));

ALTER TABLE connector_subscriptions
    DROP CONSTRAINT IF EXISTS chk_connector_sub_provider;

ALTER TABLE connector_subscriptions
    ADD CONSTRAINT chk_connector_sub_provider
    CHECK (provider IN ('GITHUB', 'GMAIL', 'GOOGLE_SHEETS', 'GOOGLE_DRIVE', 'SLACK', 'MICROSOFT_ONEDRIVE'));
