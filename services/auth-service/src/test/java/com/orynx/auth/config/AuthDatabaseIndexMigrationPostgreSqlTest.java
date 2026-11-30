package com.orynx.auth.config;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies auth-service startup index migration idempotently creates idx_users_email
 * on an isolated PostgreSQL 17 Testcontainers instance.
 */
@Testcontainers(disabledWithoutDocker = true)
class AuthDatabaseIndexMigrationPostgreSqlTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_auth_idx_test")
            .withUsername("testuser")
            .withPassword("testpass");

    private static JdbcTemplate jdbcTemplate;
    private static TransactionTemplate transactionTemplate;

    @BeforeAll
    static void setUpAll() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());

        jdbcTemplate = new JdbcTemplate(dataSource);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    @DisplayName("auth-service DatabaseIndexMigration idempotently creates idx_users_email on PostgreSQL")
    void authDatabaseIndexMigrationCreatesEmailIndexIdempotently() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS users (
                id BIGSERIAL PRIMARY KEY,
                email VARCHAR(255),
                password VARCHAR(255),
                role VARCHAR(50)
            )
        """);

        DatabaseIndexMigration migration = new DatabaseIndexMigration(jdbcTemplate, transactionTemplate);
        migration.run(new DefaultApplicationArguments());
        migration.run(new DefaultApplicationArguments());

        Set<String> indexes = jdbcTemplate.queryForList(
                        "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'users'",
                        String.class
                )
                .stream()
                .collect(Collectors.toSet());

        assertThat(indexes).contains(DatabaseIndexMigration.INDEX_NAME);
    }
}
