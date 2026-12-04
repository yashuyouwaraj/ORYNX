-- =============================================================================
-- OrynX Memory Service Backfill Migration (Idempotent & Restart-Safe)
-- =============================================================================
-- Copies rows from orchestrator-service's organizational_memory_entries into
-- memory-service's memory_service_entries while keeping organizational_memory_entries
-- completely untouched for rollback safety.
--
-- Recommended execution: use scripts/migration/backfill-memory-service.sh or
-- scripts/migration/backfill-memory-service.ps1 (defaults to --dry-run / -DryRun).
-- =============================================================================

-- 1. Pre-flight / Dry-Run Audit Query (read-only)
SELECT
    COUNT(*) AS total_source_rows,
    COUNT(*) FILTER (
        WHERE user_id IS NOT NULL
          AND scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
          AND scope_key IS NOT NULL AND scope_key <> ''
          AND memory_key IS NOT NULL AND memory_key <> ''
          AND value_json IS NOT NULL
          AND version IS NOT NULL
          AND created_at IS NOT NULL
          AND updated_at IS NOT NULL
    ) AS valid_source_rows,
    COUNT(*) FILTER (
        WHERE (
            user_id IS NOT NULL
            AND scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
            AND scope_key IS NOT NULL AND scope_key <> ''
            AND memory_key IS NOT NULL AND memory_key <> ''
            AND value_json IS NOT NULL
            AND version IS NOT NULL
            AND created_at IS NOT NULL
            AND updated_at IS NOT NULL
        ) IS NOT TRUE
    ) AS invalid_source_rows,
    COUNT(*) FILTER (
        WHERE expires_at IS NULL OR expires_at > (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT
    ) AS active_source_rows
FROM organizational_memory_entries;

-- 2. Batched Idempotent Backfill Template (cursor-based: :last_id, :batch_size)
-- Preserves original IDs, tenant ownership, scopes, provenance, versions, and timestamps.
-- Skips duplicates/conflicts safely via ON CONFLICT DO NOTHING.
INSERT INTO memory_service_entries (
    id,
    user_id,
    scope,
    scope_key,
    memory_key,
    value_json,
    tags_json,
    source_agent_key,
    source_execution_id,
    expires_at,
    version,
    created_at,
    updated_at
)
SELECT
    s.id,
    s.user_id,
    s.scope,
    s.scope_key,
    s.memory_key,
    s.value_json,
    s.tags_json,
    s.source_agent_key,
    s.source_execution_id,
    s.expires_at,
    s.version,
    s.created_at,
    s.updated_at
FROM organizational_memory_entries s
WHERE s.id > :last_id
  AND s.user_id IS NOT NULL
  AND s.scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
  AND s.scope_key IS NOT NULL AND s.scope_key <> ''
  AND s.memory_key IS NOT NULL AND s.memory_key <> ''
  AND s.value_json IS NOT NULL
  AND s.version IS NOT NULL
  AND s.created_at IS NOT NULL
  AND s.updated_at IS NOT NULL
ORDER BY s.id ASC
LIMIT :batch_size
ON CONFLICT DO NOTHING;

-- 3. Sequence Synchronization (run after backfill completes)
SELECT setval(
    pg_get_serial_sequence('memory_service_entries', 'id'),
    COALESCE((SELECT MAX(id) FROM memory_service_entries), 1),
    (SELECT EXISTS (SELECT 1 FROM memory_service_entries))
);

-- 4. Post-Migration Reconciliation Verification
SELECT
    (SELECT COUNT(*) FROM organizational_memory_entries) AS source_total,
    (SELECT COUNT(*) FROM memory_service_entries) AS target_total,
    (
        SELECT COUNT(*)
        FROM organizational_memory_entries s
        LEFT JOIN memory_service_entries t
               ON t.user_id = s.user_id
              AND t.scope = s.scope
              AND t.scope_key = s.scope_key
              AND t.memory_key = s.memory_key
        WHERE s.user_id IS NOT NULL
          AND s.scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
          AND s.scope_key IS NOT NULL AND s.scope_key <> ''
          AND s.memory_key IS NOT NULL AND s.memory_key <> ''
          AND s.value_json IS NOT NULL
          AND s.version IS NOT NULL
          AND s.created_at IS NOT NULL
          AND s.updated_at IS NOT NULL
          AND t.id IS NULL
    ) AS missing_valid_rows,
    (
        SELECT COUNT(*)
        FROM organizational_memory_entries s
        JOIN memory_service_entries t
          ON t.user_id = s.user_id
         AND t.scope = s.scope
         AND t.scope_key = s.scope_key
         AND t.memory_key = s.memory_key
        WHERE s.user_id IS NOT NULL
          AND s.scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
          AND s.scope_key IS NOT NULL AND s.scope_key <> ''
          AND s.memory_key IS NOT NULL AND s.memory_key <> ''
          AND s.value_json IS NOT NULL
          AND s.version IS NOT NULL
          AND s.created_at IS NOT NULL
          AND s.updated_at IS NOT NULL
          AND (
              t.value_json IS DISTINCT FROM s.value_json
              OR t.tags_json IS DISTINCT FROM s.tags_json
              OR t.source_agent_key IS DISTINCT FROM s.source_agent_key
              OR t.source_execution_id IS DISTINCT FROM s.source_execution_id
              OR t.expires_at IS DISTINCT FROM s.expires_at
              OR t.version IS DISTINCT FROM s.version
          )
    ) AS mismatched_rows,
    (
        SELECT COUNT(*)
        FROM organizational_memory_entries s
        JOIN memory_service_entries t
          ON t.id = s.id
        WHERE s.user_id IS NOT NULL
          AND s.scope IN ('ORG', 'WORKFLOW', 'AGENT', 'EXECUTION')
          AND s.scope_key IS NOT NULL AND s.scope_key <> ''
          AND s.memory_key IS NOT NULL AND s.memory_key <> ''
          AND s.value_json IS NOT NULL
          AND s.version IS NOT NULL
          AND s.created_at IS NOT NULL
          AND s.updated_at IS NOT NULL
          AND (
              t.user_id IS DISTINCT FROM s.user_id
              OR t.scope IS DISTINCT FROM s.scope
              OR t.scope_key IS DISTINCT FROM s.scope_key
              OR t.memory_key IS DISTINCT FROM s.memory_key
          )
    ) AS id_conflicts;
