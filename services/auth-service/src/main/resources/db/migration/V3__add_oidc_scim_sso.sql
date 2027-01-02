-- Wave 5: Optional OIDC SSO & SCIM v2 Provisioning Schema (auth-service)
-- Additive migration; existing JWT/RBAC authentication remains unchanged.

CREATE TABLE IF NOT EXISTS sso_oidc_providers (
    id              BIGSERIAL PRIMARY KEY,
    org_key         VARCHAR(64)  NOT NULL,
    issuer_uri      VARCHAR(255) NOT NULL,
    client_id       VARCHAR(128) NOT NULL,
    allowed_domains VARCHAR(500),
    default_role    VARCHAR(32)  NOT NULL DEFAULT 'USER',
    enabled         BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_sso_oidc_org_key UNIQUE (org_key)
);

CREATE TABLE IF NOT EXISTS scim_tokens (
    id         BIGSERIAL PRIMARY KEY,
    org_key    VARCHAR(64) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    active     BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at BIGINT      NOT NULL,
    CONSTRAINT uk_scim_tokens_hash UNIQUE (token_hash)
);

CREATE TABLE IF NOT EXISTS scim_groups (
    id           BIGSERIAL PRIMARY KEY,
    org_key      VARCHAR(64)  NOT NULL,
    external_id  VARCHAR(128) NOT NULL,
    display_name VARCHAR(120) NOT NULL,
    mapped_role  VARCHAR(32)  NOT NULL,
    created_at   BIGINT       NOT NULL,
    CONSTRAINT uk_scim_groups_org_ext UNIQUE (org_key, external_id)
);
