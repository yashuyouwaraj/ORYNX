-- Wave 3: Mission Debates, Reflections, Agent Evolution & Continuous Mission Controls
-- Additive migration preserving existing missions & schedules schema.

CREATE TABLE IF NOT EXISTS mission_debates (
    id               BIGSERIAL PRIMARY KEY,
    debate_id        VARCHAR(64)   NOT NULL,
    user_id          BIGINT        NOT NULL,
    org_ref_id       BIGINT,
    mission_id       VARCHAR(128)  NOT NULL,
    topic            VARCHAR(500)  NOT NULL,
    rounds_executed  INT           NOT NULL,
    max_rounds       INT           NOT NULL,
    token_budget     INT           NOT NULL,
    tokens_used      INT           NOT NULL,
    verdict          VARCHAR(32)   NOT NULL,
    confidence_score DOUBLE PRECISION NOT NULL,
    requires_hitl    BOOLEAN       NOT NULL DEFAULT TRUE,
    transcript_json  TEXT          NOT NULL,
    created_at       BIGINT        NOT NULL,
    CONSTRAINT uk_mission_debates_did UNIQUE (debate_id),
    CONSTRAINT chk_mission_debates_rounds CHECK (rounds_executed >= 1 AND rounds_executed <= 3)
);

CREATE TABLE IF NOT EXISTS mission_reflections (
    id                  BIGSERIAL PRIMARY KEY,
    reflection_id       VARCHAR(64)  NOT NULL,
    user_id             BIGINT       NOT NULL,
    org_ref_id          BIGINT,
    mission_id          VARCHAR(128) NOT NULL,
    outcome             VARCHAR(32)  NOT NULL,
    quality_score       DOUBLE PRECISION NOT NULL,
    failure_category    VARCHAR(64),
    summary             TEXT         NOT NULL,
    lessons_json        TEXT         NOT NULL,
    proposals_json      TEXT         NOT NULL,
    evidence_refs_json  TEXT         NOT NULL,
    created_at          BIGINT       NOT NULL,
    CONSTRAINT uk_mission_reflections_rid UNIQUE (reflection_id)
);

CREATE TABLE IF NOT EXISTS agent_evolution_metrics (
    id                     BIGSERIAL PRIMARY KEY,
    user_id                BIGINT           NOT NULL,
    agent_key              VARCHAR(128)     NOT NULL,
    total_tasks            INT              NOT NULL DEFAULT 0,
    succeeded_tasks        INT              NOT NULL DEFAULT 0,
    failed_tasks           INT              NOT NULL DEFAULT 0,
    trust_score            DOUBLE PRECISION NOT NULL DEFAULT 0.50,
    privilege_escalation_blocked BOOLEAN    NOT NULL DEFAULT TRUE,
    updated_at             BIGINT           NOT NULL,
    CONSTRAINT uk_agent_evo_user_key UNIQUE (user_id, agent_key),
    CONSTRAINT chk_agent_evo_trust CHECK (trust_score >= 0.0 AND trust_score <= 1.0)
);

CREATE TABLE IF NOT EXISTS continuous_missions (
    id                   BIGSERIAL PRIMARY KEY,
    mission_id           VARCHAR(128) NOT NULL,
    user_id              BIGINT       NOT NULL,
    org_ref_id           BIGINT,
    schedule_id          BIGINT,
    cron_expression      VARCHAR(128) NOT NULL,
    max_runs             INT          NOT NULL,
    runs_completed       INT          NOT NULL DEFAULT 0,
    deadline_at          BIGINT,
    status               VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    last_idempotency_key VARCHAR(128),
    created_at           BIGINT       NOT NULL,
    updated_at           BIGINT       NOT NULL,
    CONSTRAINT uk_continuous_missions_mid UNIQUE (mission_id),
    CONSTRAINT chk_continuous_missions_status CHECK (status IN ('ACTIVE', 'PAUSED', 'CANCELLED', 'COMPLETED', 'EXPIRED')),
    CONSTRAINT chk_continuous_missions_max_runs CHECK (max_runs >= 1 AND max_runs <= 10000)
);
