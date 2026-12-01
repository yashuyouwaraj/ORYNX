package com.orynx.execution.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 32: Read-only PostgreSQL catalog invariant verifier for execution-service.
 * Verifies fencing/checkpoint uniqueness, required NOT NULL columns, PK identity,
 * abandoned-lease recovery index, and cross-service read-only user_secrets table presence.
 */
@Component
@ConditionalOnProperty(name = "orynx.schema.verify-invariants", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class ExecutionSchemaInvariantVerifier implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        verify();
    }

    public void verify() {
        if (!isPostgreSql()) {
            log.debug("Skipping PostgreSQL schema invariant verification on non-PostgreSQL datasource");
            return;
        }
        List<String> violations = new ArrayList<>();

        // 1. Primary key on natural-key coordination table & identity on surrogate PKs
        verifyPrimaryKey("workflow_execution_coordination", List.of("execution_id"), violations);
        for (String table : List.of("workflow_task_checkpoints", "execution_outbox_events", "execution_outbox_replay_audit")) {
            verifyIdentityOrDefault(table, "id", violations);
        }

        // 2. Unique constraints for atomic checkpoint row-locking & outbox identity/ordering
        verifyUniqueConstraint("workflow_task_checkpoints", "uk_exec_task_checkpoint",
                List.of("execution_id", "task_key"), violations);
        verifyUniqueConstraint("execution_outbox_events", "uk_exec_outbox_event_id",
                List.of("event_id"), violations);
        verifyUniqueConstraint("execution_outbox_events", "uk_exec_outbox_agg_seq",
                List.of("aggregate_id", "aggregate_sequence"), violations);

        // 3. Check constraints & foreign keys (Step 33B)
        verifyCheckConstraintTokens("execution_outbox_events", "chk_exec_outbox_status",
                List.of("PENDING", "CLAIMED", "RETRY_WAIT", "PUBLISHED", "DEAD_LETTERED"), violations);
        verifyCheckConstraintExists("execution_outbox_events", "chk_exec_outbox_attempts", violations);
        verifyCheckConstraintExists("execution_outbox_events", "chk_exec_outbox_replay_count", violations);
        verifyCheckConstraintExists("execution_outbox_events", "chk_exec_outbox_agg_seq", violations);
        verifyCheckConstraintExists("execution_outbox_replay_audit", "chk_exec_outbox_replay_seq", violations);
        verifyCheckConstraintTokens("execution_outbox_replay_audit", "chk_exec_outbox_replay_prev_status",
                List.of("DEAD_LETTERED"), violations);
        verifyCheckConstraintTokens("execution_outbox_replay_audit", "chk_exec_outbox_replay_res_status",
                List.of("PENDING"), violations);
        verifyForeignKeyWithDeleteRule("execution_outbox_replay_audit", "outbox_event_id",
                "execution_outbox_events", "n", violations);

        // 4. Required NOT NULL columns on coordination, checkpoints, and outbox tables
        for (String col : List.of("execution_id", "workflow_id", "status", "acquired_at", "generation", "recovery_attempts", "outbox_sequence")) {
            verifyNotNull("workflow_execution_coordination", col, violations);
        }
        for (String col : List.of("execution_id", "workflow_id", "task_key", "status", "execution_generation", "attempt", "updated_at")) {
            verifyNotNull("workflow_task_checkpoints", col, violations);
        }
        for (String col : List.of("event_id", "aggregate_type", "aggregate_id", "aggregate_sequence", "event_type",
                "topic", "partition_key", "payload_json", "status", "attempt_count", "max_attempts",
                "next_attempt_at", "replay_count", "created_at", "updated_at")) {
            verifyNotNull("execution_outbox_events", col, violations);
        }
        for (String col : List.of("event_id", "replay_sequence", "replayed_at",
                "initiated_by", "reason", "previous_status", "resulting_status")) {
            verifyNotNull("execution_outbox_replay_audit", col, violations);
        }

        // 5. Recovery, checkpoint, and outbox indexes
        verifyIndexColumns("workflow_execution_coordination", "idx_exec_coord_status_lease",
                List.of("status", "lease_expires_at"), violations);
        verifyIndexColumns("workflow_execution_coordination", "idx_exec_coord_wf_id",
                List.of("workflow_id"), violations);
        verifyIndexColumns("workflow_task_checkpoints", "idx_exec_task_cp_exec",
                List.of("execution_id"), violations);
        verifyIndexColumns("workflow_task_checkpoints", "idx_exec_task_cp_exec_status",
                List.of("execution_id", "status"), violations);
        verifyPartialIndexColumns("execution_outbox_events", "idx_exec_outbox_active_poll",
                List.of("status", "next_attempt_at", "id"), violations);
        verifyPartialIndexColumns("execution_outbox_events", "idx_exec_outbox_aggregate_blocking",
                List.of("aggregate_id", "aggregate_sequence"), violations);
        verifyPartialIndexColumns("execution_outbox_events", "idx_exec_outbox_published_cleanup",
                List.of("published_at", "id"), violations);
        verifyIndexColumns("execution_outbox_replay_audit", "idx_exec_outbox_replay_audit_event",
                List.of("event_id", "replay_sequence"), violations);
        verifyIndexColumns("execution_outbox_replay_audit", "idx_exec_outbox_replay_audit_outbox_id",
                List.of("outbox_event_id"), violations);

        // 6. Cross-service read-only dependency on orchestrator-owned user_secrets
        for (String col : List.of("id", "user_id", "secret_key", "encrypted_value", "iv", "key_version")) {
            verifyNotNull("user_secrets", col, violations);
        }

        if (!violations.isEmpty()) {
            String message = "execution-service PostgreSQL schema invariant verification failed: "
                    + String.join("; ", violations);
            log.error(message);
            throw new IllegalStateException(message);
        }
        log.info("execution-service PostgreSQL schema invariants verified cleanly");
    }

    private boolean isPostgreSql() {
        return Boolean.TRUE.equals(jdbcTemplate.execute((ConnectionCallback<Boolean>) conn ->
                "PostgreSQL".equalsIgnoreCase(conn.getMetaData().getDatabaseProductName())
        ));
    }

    private void verifyPrimaryKey(String table, List<String> expectedCols, List<String> violations) {
        List<String> actualCols = jdbcTemplate.query(
                """
                SELECT a.attname
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.contype = 'p'
                ORDER BY k.ord
                """,
                (rs, rowNum) -> rs.getString(1),
                table
        );
        if (!expectedCols.equals(actualCols)) {
            violations.add("PRIMARY KEY on " + table + " expected columns " + expectedCols + " but found " + actualCols);
        }
    }

    private void verifyIdentityOrDefault(String table, String column, List<String> violations) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT CASE WHEN is_identity = 'YES' OR column_default IS NOT NULL THEN 'OK' ELSE 'MISSING' END
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column
        );
        if (rows.isEmpty() || !"OK".equals(rows.get(0))) {
            violations.add("Missing identity/default generator on " + table + "." + column);
        }
    }

    private void verifyNotNull(String table, String column, List<String> violations) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column
        );
        if (rows.isEmpty() || !"NO".equalsIgnoreCase(rows.get(0))) {
            violations.add("Column " + table + "." + column + " must be NOT NULL (found is_nullable=" + rows + ")");
        }
    }

    private void verifyUniqueConstraint(String table, String constraintName, List<String> expectedCols, List<String> violations) {
        List<String> actualCols = jdbcTemplate.query(
                """
                SELECT a.attname
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'u'
                ORDER BY k.ord
                """,
                (rs, rowNum) -> rs.getString(1),
                table, constraintName
        );
        if (!expectedCols.equals(actualCols)) {
            violations.add("Unique constraint " + constraintName + " on " + table
                    + " expected columns " + expectedCols + " but found " + actualCols);
        }
    }

    private static final Pattern QUOTED_LITERAL_PATTERN = Pattern.compile("'([^']+)'");

    private void verifyCheckConstraintTokens(String table, String constraintName, List<String> requiredTokens, List<String> violations) {
        List<String> defs = jdbcTemplate.query(
                """
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'c'
                """,
                (rs, rowNum) -> rs.getString(1),
                table, constraintName
        );
        if (defs.isEmpty()) {
            violations.add("Missing CHECK constraint " + constraintName + " on " + table);
            return;
        }
        Set<String> actualTokens = new LinkedHashSet<>();
        Matcher matcher = QUOTED_LITERAL_PATTERN.matcher(defs.get(0));
        while (matcher.find()) {
            actualTokens.add(matcher.group(1));
        }
        Set<String> expectedSet = new LinkedHashSet<>(requiredTokens);
        for (String token : expectedSet) {
            if (!actualTokens.contains(token)) {
                violations.add("CHECK constraint " + constraintName + " on " + table + " missing required value '" + token + "'");
            }
        }
        Set<String> unexpected = new LinkedHashSet<>(actualTokens);
        unexpected.removeAll(expectedSet);
        if (!unexpected.isEmpty()) {
            violations.add("CHECK constraint " + constraintName + " on " + table + " contains unexpected value(s) " + unexpected);
        }
    }

    private void verifyCheckConstraintExists(String table, String constraintName, List<String> violations) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'c'
                """,
                Integer.class,
                table, constraintName
        );
        if (count == null || count == 0) {
            violations.add("Missing CHECK constraint " + constraintName + " on " + table);
        }
    }

    private void verifyForeignKeyWithDeleteRule(String table, String column, String targetTable,
                                                String expectedConfDelType, List<String> violations) {
        List<String> delTypes = jdbcTemplate.query(
                """
                SELECT c.confdeltype::text
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_class rt ON c.confrelid = rt.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(c.conkey)
                WHERE n.nspname = 'public'
                  AND c.contype = 'f'
                  AND t.relname = ?
                  AND a.attname = ?
                  AND rt.relname = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column, targetTable
        );
        if (delTypes.isEmpty() || !expectedConfDelType.equals(delTypes.get(0))) {
            violations.add("Foreign key on " + table + "." + column + " -> " + targetTable
                    + " expected confdeltype='" + expectedConfDelType + "' but found " + delTypes);
        }
    }

    private void verifyPartialIndexColumns(String table, String indexName, List<String> expectedCols, List<String> violations) {
        verifyIndexColumns(table, indexName, expectedCols, violations);
        List<String> predicates = jdbcTemplate.query(
                """
                SELECT pg_get_expr(ix.indpred, ix.indrelid)
                FROM pg_class t
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_index ix ON t.oid = ix.indrelid
                JOIN pg_class i ON i.oid = ix.indexrelid
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND i.relname = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, indexName
        );
        if (predicates.isEmpty() || predicates.get(0) == null || predicates.get(0).isBlank()) {
            violations.add("Index " + indexName + " on " + table + " must be a partial index with a WHERE predicate");
        }
    }

    private void verifyIndexColumns(String table, String indexName, List<String> expectedCols, List<String> violations) {
        List<String> actualCols = jdbcTemplate.query(
                """
                SELECT a.attname
                FROM pg_class t
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_index ix ON t.oid = ix.indrelid
                JOIN pg_class i ON i.oid = ix.indexrelid
                JOIN unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND i.relname = ?
                ORDER BY k.ord
                """,
                (rs, rowNum) -> rs.getString(1),
                table, indexName
        );
        if (!expectedCols.equals(actualCols)) {
            violations.add("Index " + indexName + " on " + table + " expected columns " + expectedCols + " but found " + actualCols);
        }
    }
}
