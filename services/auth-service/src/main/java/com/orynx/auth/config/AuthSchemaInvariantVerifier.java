package com.orynx.auth.config;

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
 * Step 32: Read-only PostgreSQL catalog invariant verifier for auth-service.
 * Runs after Flyway and Hibernate ddl-auto=validate to catch schema invariants
 * that Hibernate validation does not check (identity generation, index definitions).
 */
@Component
@ConditionalOnProperty(name = "orynx.schema.verify-invariants", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class AuthSchemaInvariantVerifier implements ApplicationRunner {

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

        verifyIdentityOrDefault("users", "id", violations);
        verifyIndexColumns("users", "idx_users_email", List.of("email"), violations);
        verifyIdentityOrDefault("auth_role_audit", "id", violations);
        verifyIndexColumns("auth_login_attempts", "idx_auth_login_attempts_expires", List.of("expires_at"), violations);
        verifyIndexColumns("auth_revoked_tokens", "idx_auth_revoked_tokens_expires", List.of("expires_at"), violations);
        for (String ssoTable : List.of("sso_oidc_providers", "scim_tokens", "scim_groups", "scim_users", "scim_audit_events")) {
            verifyIdentityOrDefault(ssoTable, "id", violations);
        }

        if (!violations.isEmpty()) {
            String message = "auth-service PostgreSQL schema invariant verification failed: " + String.join("; ", violations);
            log.error(message);
            throw new IllegalStateException(message);
        }
        log.info("auth-service PostgreSQL schema invariants verified cleanly");
    }

    private boolean isPostgreSql() {
        return Boolean.TRUE.equals(jdbcTemplate.execute((ConnectionCallback<Boolean>) conn ->
                "PostgreSQL".equalsIgnoreCase(conn.getMetaData().getDatabaseProductName())
        ));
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
