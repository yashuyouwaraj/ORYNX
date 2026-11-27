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
import java.util.List;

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

        // 1. Primary key on natural-key coordination table & identity on surrogate PK
        verifyPrimaryKey("workflow_execution_coordination", List.of("workflow_id"), violations);
        verifyIdentityOrDefault("workflow_task_checkpoints", "id", violations);

        // 2. Unique constraint for atomic checkpoint row-locking
        verifyUniqueConstraint("workflow_task_checkpoints", "uk_wf_task_checkpoint",
                List.of("workflow_id", "task_key"), violations);

        // 3. Required NOT NULL columns on coordination & checkpoints
        for (String col : List.of("workflow_id", "status", "acquired_at", "generation", "recovery_attempts")) {
            verifyNotNull("workflow_execution_coordination", col, violations);
        }
        for (String col : List.of("workflow_id", "task_key", "status", "execution_generation", "attempt", "updated_at")) {
            verifyNotNull("workflow_task_checkpoints", col, violations);
        }

        // 4. Recovery & checkpoint indexes
        verifyIndexColumns("workflow_execution_coordination", "idx_exec_coord_status_lease",
                List.of("status", "lease_expires_at"), violations);
        verifyIndexColumns("workflow_task_checkpoints", "idx_wf_task_cp_wf",
                List.of("workflow_id"), violations);
        verifyIndexColumns("workflow_task_checkpoints", "idx_wf_task_cp_wf_status",
                List.of("workflow_id", "status"), violations);

        // 5. Cross-service read-only dependency on orchestrator-owned user_secrets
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
