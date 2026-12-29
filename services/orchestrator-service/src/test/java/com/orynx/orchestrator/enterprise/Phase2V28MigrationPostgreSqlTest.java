package com.orynx.orchestrator.enterprise;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.TimeZone;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class Phase2V28MigrationPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_p2_v28_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @Test
    void v28MigratesSafelyFromV27EnforcesFkImmutabilityAndIndexes() throws Exception {
        // Migrate to V27 first and seed pre-V28 legacy records
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .target("27")
                .load()
                .migrate();

        try (Connection c = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO enterprise_organizations (id, org_key, display_name, owner_user_id, status, version, created_at, updated_at) "
                    + "VALUES (100, 'org-a', 'Org A', 7, 'ACTIVE', 0, 1000, 1000)");
            st.executeUpdate("INSERT INTO enterprise_organizations (id, org_key, display_name, owner_user_id, status, version, created_at, updated_at) "
                    + "VALUES (200, 'org-b', 'Org B', 7, 'ACTIVE', 0, 1000, 1000)");
            st.executeUpdate("INSERT INTO workflows (id, name, goal, status, scheduled, user_id, current_version, auto_trigger_on_dependency) "
                    + "VALUES (500, 'legacy-wf', 'goal', 'CREATED', false, 7, 1, false)");
            st.executeUpdate("INSERT INTO missions (id, mission_id, user_id, workflow_id, state, current_plan_version, generation, version, created_at, updated_at) "
                    + "VALUES (600, 'legacy-m', 7, 500, 'DRAFT', 0, 1, 0, 1000, 1000)");
        }

        // Apply V28
        var res = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .load()
                .migrate();
        assertThat(res.migrationsExecuted).isEqualTo(1);
        assertThat(res.targetSchemaVersion).isEqualTo("28");

        try (Connection c = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = c.createStatement()) {
            // 1. Legacy rows remain NULL (no arbitrary backfill)
            try (ResultSet rs = st.executeQuery("SELECT org_ref_id FROM workflows WHERE id = 500")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1)).isNull();
            }
            try (ResultSet rs = st.executeQuery("SELECT org_ref_id FROM missions WHERE id = 600")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1)).isNull();
            }

            // 2. Partial indexes exist
            Set<String> indexes = new HashSet<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT indexname FROM pg_indexes WHERE tablename IN ('workflows','missions')")) {
                while (rs.next()) {
                    indexes.add(rs.getString(1));
                }
            }
            assertThat(indexes).contains(
                    "idx_workflows_org_user_id",
                    "idx_workflows_org_status_id",
                    "idx_missions_org_user_state"
            );

            // 3. Foreign key rejects nonexistent org_ref_id
            assertThatThrownBy(() -> st.executeUpdate(
                    "INSERT INTO workflows (id, name, goal, status, scheduled, user_id, org_ref_id, current_version, auto_trigger_on_dependency) "
                            + "VALUES (501, 'bad-fk', 'goal', 'CREATED', false, 7, 999999, 1, false)"))
                    .isInstanceOf(SQLException.class);

            // 4. Valid org-owned workflow & mission insert cleanly
            st.executeUpdate("INSERT INTO workflows (id, name, goal, status, scheduled, user_id, org_ref_id, current_version, auto_trigger_on_dependency) "
                    + "VALUES (502, 'org-wf', 'goal', 'CREATED', false, 7, 100, 1, false)");
            st.executeUpdate("INSERT INTO missions (id, mission_id, user_id, workflow_id, org_ref_id, state, current_plan_version, generation, version, created_at, updated_at) "
                    + "VALUES (602, 'org-m', 7, 502, 100, 'DRAFT', 0, 1, 0, 1000, 1000)");

            // 5. Immutability trigger blocks changing non-null org_ref_id on workflows and missions
            assertThatThrownBy(() -> st.executeUpdate("UPDATE workflows SET org_ref_id = 200 WHERE id = 502"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> st.executeUpdate("UPDATE workflows SET org_ref_id = NULL WHERE id = 502"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> st.executeUpdate("UPDATE missions SET org_ref_id = 200 WHERE id = 602"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("immutable");
            assertThatThrownBy(() -> st.executeUpdate("UPDATE missions SET org_ref_id = NULL WHERE id = 602"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("immutable");
        }
    }
}
