package com.example.configmgr.task;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B5a：tasks 身份列与 owner-scoped 幂等唯一约束必须由 H2 迁移实际建立。
 */
class TaskOwnershipMigrationTest {

    @Test
    void migrationAddsOwnerColumns() throws Exception {
        String url = dbUrl("columns");
        migrateLatest(url);

        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
                     + "WHERE TABLE_NAME = 'TASKS' AND COLUMN_NAME IN ('TENANT_ID', 'USER_ID')")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isIn("TENANT_ID", "USER_ID");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isIn("TENANT_ID", "USER_ID");
        }
    }

    @Test
    void aiIdempotencyUniqueConstraintsAreOwnerScoped() throws Exception {
        String url = dbUrl("unique");
        migrateLatest(url);

        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement s = c.createStatement()) {
            insertTask(s, 1L, 101L, "run-owner-scoped");
            insertTask(s, 2L, 202L, "run-owner-scoped");
        }

        assertThatThrownBy(() -> {
            try (Connection c = DriverManager.getConnection(url, "sa", "");
                 Statement s = c.createStatement()) {
                insertTask(s, 1L, 101L, "run-owner-scoped");
            }
        }).isInstanceOf(SQLException.class);
    }

    @Test
    void postgresV9DeclaresOwnerColumnsAndOwnerScopedConstraints() throws Exception {
        String h2 = normalized(Files.readString(
                Path.of("src/main/resources/db/migration/V9__task_ownership.sql"), StandardCharsets.UTF_8));
        String postgres = normalized(Files.readString(
                Path.of("src/main/resources/db/postgresql/V9__task_ownership.sql"), StandardCharsets.UTF_8));

        for (String dialect : java.util.List.of(h2, postgres)) {
            assertThat(dialect).contains("ADD COLUMN tenant_id BIGINT");
            assertThat(dialect).contains("ADD COLUMN user_id BIGINT");
            assertThat(dialect).contains("UNIQUE (tenant_id, user_id, ai_create_run)");
            assertThat(dialect).contains("UNIQUE (tenant_id, user_id, ai_create_key)");
        }
    }

    private void insertTask(Statement statement, long tenantId, long userId, String run) throws SQLException {
        statement.executeUpdate("INSERT INTO tasks(type, title, current_step, status, tenant_id, user_id, ai_create_run) "
                + "VALUES ('EXPORT', 'owner-unique', 'SELECT_DEFS', 'ACTIVE', "
                + tenantId + ", " + userId + ", '" + run + "')");
    }

    private void migrateLatest(String url) {
        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private static String normalized(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    private String dbUrl(String name) {
        return "jdbc:h2:mem:b5a-owner-" + name + "-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }
}
