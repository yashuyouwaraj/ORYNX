package com.orynx.orchestrator.secrets;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated PostgreSQL 17 Testcontainers verification for WS-2D migration V26__harden_user_secrets_lifecycle.sql.
 * Never touches the live database.
 */
@Testcontainers(disabledWithoutDocker = true)
class Ws2UserSecretsMigrationPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws2_test")
            .withUsername("test")
            .withPassword("test");

    @BeforeAll
    static void beforeAll() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void afterAll() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Test
    void v26MigrationPreservesExistingRowsConstraintsAndAddsNullableLifecycleColumnsAndIndexes() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 1. Migrate to V25 (pre-WS-2 state)
        Flyway v25 = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .target("25")
                .load();
        v25.migrate();

        // 2. Seed a legacy encrypted row before V26
        Instant ts = Instant.parse("2026-12-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO user_secrets (user_id, secret_key, encrypted_value, iv, key_version, created_at, updated_at)
                VALUES (7, 'LEGACY_KEY', 'c3ludGhldGljLWN0', 'c3ludGhldGljLWl2', 1, ?::timestamptz, ?::timestamptz)
                """, ts.toString(), ts.toString());
        Long legacyId = jdbc.queryForObject(
                "SELECT id FROM user_secrets WHERE user_id = 7 AND secret_key = 'LEGACY_KEY'", Long.class);

        // 3. Apply V26 additive migration
        Flyway v26 = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .validateOnMigrate(true)
                .load();
        var result = v26.migrate();
        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(result.targetSchemaVersion).isEqualTo("26");

        // 4. Existing row preserved verbatim; new columns nullable and NULL for legacy rows
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM user_secrets WHERE id = ?", legacyId);
        assertThat(((Number) row.get("user_id")).longValue()).isEqualTo(7L);
        assertThat(row.get("secret_key")).isEqualTo("LEGACY_KEY");
        assertThat(row.get("encrypted_value")).isEqualTo("c3ludGhldGljLWN0");
        assertThat(row.get("iv")).isEqualTo("c3ludGhldGljLWl2");
        assertThat(((Number) row.get("key_version")).intValue()).isEqualTo(1);
        assertThat(row.get("org_id")).isNull();
        assertThat(row.get("expires_at")).isNull();
        assertThat(row.get("revoked_at")).isNull();
        assertThat(row.get("last_used_at")).isNull();

        // 5. Verify new columns exist with expected types and nullability
        List<Map<String, Object>> cols = jdbc.queryForList("""
                SELECT column_name, is_nullable
                FROM information_schema.columns
                WHERE table_name = 'user_secrets'
                  AND column_name IN ('org_id', 'expires_at', 'revoked_at', 'last_used_at')
                ORDER BY column_name
                """);
        assertThat(cols).hasSize(4);
        assertThat(cols).allSatisfy(c -> assertThat(c.get("is_nullable")).isEqualTo("YES"));

        // 6. Existing unique constraint uk_user_secrets_user_key remains enforced
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO user_secrets (user_id, secret_key, encrypted_value, iv, key_version, created_at, updated_at)
                VALUES (7, 'LEGACY_KEY', 'dup', 'dup', 2, now(), now())
                """))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 7. Partial indexes created
        List<String> idxNames = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'user_secrets' ORDER BY indexname",
                String.class);
        assertThat(idxNames).contains(
                "idx_user_secrets_user",
                "idx_user_secrets_org_active",
                "idx_user_secrets_expiry_active"
        );

        // 8. Non-destructive rollback SQL leaves original legacy row intact
        jdbc.execute("DROP INDEX IF EXISTS idx_user_secrets_org_active");
        jdbc.execute("DROP INDEX IF EXISTS idx_user_secrets_expiry_active");
        jdbc.execute("""
                ALTER TABLE user_secrets
                  DROP COLUMN IF EXISTS last_used_at,
                  DROP COLUMN IF EXISTS revoked_at,
                  DROP COLUMN IF EXISTS expires_at,
                  DROP COLUMN IF EXISTS org_id
                """);
        Map<String, Object> afterRollback = jdbc.queryForMap("SELECT * FROM user_secrets WHERE id = ?", legacyId);
        assertThat(afterRollback.get("secret_key")).isEqualTo("LEGACY_KEY");
        assertThat(afterRollback.get("encrypted_value")).isEqualTo("c3ludGhldGljLWN0");
    }
}
