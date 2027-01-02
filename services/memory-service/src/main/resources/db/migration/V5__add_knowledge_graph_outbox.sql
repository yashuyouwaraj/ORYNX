-- Wave 3: Authoritative PostgreSQL Knowledge Graph + Optional Neo4j Outbox Sync
-- PostgreSQL remains authoritative for ownership, provenance, and retention.

CREATE TABLE IF NOT EXISTS memory_graph_nodes (
    id              BIGSERIAL PRIMARY KEY,
    node_id         VARCHAR(96)  NOT NULL,
    user_id         BIGINT       NOT NULL,
    org_ref_id      BIGINT,
    node_type       VARCHAR(40)  NOT NULL,
    label           VARCHAR(200) NOT NULL,
    provenance_ref  VARCHAR(200),
    properties_json TEXT,
    expires_at      BIGINT,
    created_at      BIGINT       NOT NULL,
    updated_at      BIGINT       NOT NULL,
    CONSTRAINT uk_mem_graph_nodes_id UNIQUE (node_id)
);

CREATE INDEX IF NOT EXISTS idx_mem_graph_nodes_user_org
    ON memory_graph_nodes (user_id, org_ref_id, node_type);

CREATE TABLE IF NOT EXISTS memory_graph_edges (
    id              BIGSERIAL PRIMARY KEY,
    edge_id         VARCHAR(96)  NOT NULL,
    user_id         BIGINT       NOT NULL,
    org_ref_id      BIGINT,
    source_node_id  VARCHAR(96)  NOT NULL,
    target_node_id  VARCHAR(96)  NOT NULL,
    relation_type   VARCHAR(64)  NOT NULL,
    provenance_ref  VARCHAR(200),
    weight          DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    properties_json TEXT,
    created_at      BIGINT       NOT NULL,
    CONSTRAINT uk_mem_graph_edges_id UNIQUE (edge_id)
);

CREATE INDEX IF NOT EXISTS idx_mem_graph_edges_user_org_src
    ON memory_graph_edges (user_id, org_ref_id, source_node_id);

CREATE INDEX IF NOT EXISTS idx_mem_graph_edges_user_org_tgt
    ON memory_graph_edges (user_id, org_ref_id, target_node_id);

CREATE TABLE IF NOT EXISTS memory_graph_outbox (
    id             BIGSERIAL PRIMARY KEY,
    event_id       VARCHAR(64)  NOT NULL,
    operation      VARCHAR(24)  NOT NULL,
    entity_type    VARCHAR(24)  NOT NULL,
    entity_id      VARCHAR(96)  NOT NULL,
    payload_json   TEXT         NOT NULL,
    status         VARCHAR(24)  NOT NULL DEFAULT 'PENDING',
    attempts       INT          NOT NULL DEFAULT 0,
    last_error     VARCHAR(500),
    created_at     BIGINT       NOT NULL,
    updated_at     BIGINT       NOT NULL,
    CONSTRAINT uk_mem_graph_outbox_event_id UNIQUE (event_id),
    CONSTRAINT chk_mem_graph_outbox_status CHECK (status IN ('PENDING', 'SYNCED', 'FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_mem_graph_outbox_status_created
    ON memory_graph_outbox (status, created_at ASC);
