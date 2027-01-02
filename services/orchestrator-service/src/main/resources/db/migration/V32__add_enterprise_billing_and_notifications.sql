-- Wave 5: Enterprise Billing, Notifications & Governed Self-Development Proposals
-- Additive migration; live billing & self-dev remain optional / disabled by default.

CREATE TABLE IF NOT EXISTS billing_subscriptions (
    id                    BIGSERIAL PRIMARY KEY,
    org_ref_id            BIGINT      NOT NULL,
    plan_code             VARCHAR(32) NOT NULL,
    provider              VARCHAR(24) NOT NULL,
    external_sub_id       VARCHAR(128),
    status                VARCHAR(24) NOT NULL,
    monthly_mission_quota INT         NOT NULL,
    monthly_token_quota   BIGINT      NOT NULL,
    missions_used         INT         NOT NULL DEFAULT 0,
    tokens_used           BIGINT      NOT NULL DEFAULT 0,
    created_at            BIGINT      NOT NULL,
    updated_at            BIGINT      NOT NULL,
    CONSTRAINT uk_billing_sub_org UNIQUE (org_ref_id),
    CONSTRAINT chk_billing_sub_plan CHECK (plan_code IN ('FREE', 'PRO', 'ENTERPRISE')),
    CONSTRAINT chk_billing_sub_provider CHECK (provider IN ('NONE', 'STRIPE', 'RAZORPAY')),
    CONSTRAINT chk_billing_sub_status CHECK (status IN ('ACTIVE', 'PAST_DUE', 'CANCELLED', 'TRIALING'))
);

CREATE TABLE IF NOT EXISTS billing_webhook_events (
    id             BIGSERIAL PRIMARY KEY,
    provider       VARCHAR(24)  NOT NULL,
    event_id       VARCHAR(128) NOT NULL,
    event_type     VARCHAR(64)  NOT NULL,
    payload_sha256 VARCHAR(64)  NOT NULL,
    received_at    BIGINT       NOT NULL,
    CONSTRAINT uk_billing_wh_prov_evt UNIQUE (provider, event_id)
);

CREATE TABLE IF NOT EXISTS user_notifications (
    id              BIGSERIAL PRIMARY KEY,
    notification_id VARCHAR(64)   NOT NULL,
    user_id         BIGINT        NOT NULL,
    org_ref_id      BIGINT,
    dedup_key       VARCHAR(128),
    severity        VARCHAR(16)   NOT NULL,
    title           VARCHAR(200)  NOT NULL,
    body            VARCHAR(1000) NOT NULL,
    read_at         BIGINT,
    created_at      BIGINT        NOT NULL,
    CONSTRAINT uk_user_notif_id UNIQUE (notification_id),
    CONSTRAINT chk_user_notif_severity CHECK (severity IN ('INFO', 'WARN', 'ERROR', 'CRITICAL'))
);

CREATE INDEX IF NOT EXISTS idx_user_notif_user_created
    ON user_notifications (user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS self_dev_proposals (
    id                   BIGSERIAL PRIMARY KEY,
    proposal_id          VARCHAR(64)  NOT NULL,
    user_id              BIGINT       NOT NULL,
    org_ref_id           BIGINT,
    repo_scope           VARCHAR(200) NOT NULL,
    task_scope           VARCHAR(500) NOT NULL,
    diff_summary         TEXT         NOT NULL,
    security_scan_status VARCHAR(32)  NOT NULL,
    sandbox_test_status  VARCHAR(32)  NOT NULL,
    hitl_approval_id     VARCHAR(64),
    status               VARCHAR(24)  NOT NULL,
    created_at           BIGINT       NOT NULL,
    updated_at           BIGINT       NOT NULL,
    CONSTRAINT uk_self_dev_prop_id UNIQUE (proposal_id),
    CONSTRAINT chk_self_dev_status CHECK (status IN ('PROPOSED', 'AWAITING_HITL', 'APPROVED', 'REJECTED', 'DISABLED'))
);
