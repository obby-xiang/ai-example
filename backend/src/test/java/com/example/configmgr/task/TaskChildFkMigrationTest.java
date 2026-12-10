package com.example.configmgr.task;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V1 基线子表外键：全量 V1..V8 迁移后六个 FK 均存在，孤儿子行被数据库拒绝且既有行不被暗删。
 *
 * <p>用独立 H2 内存库跑 Flyway 全量迁移，不改仓库 data 目录。
 */
class TaskChildFkMigrationTest {

    private static final String CHILD_FOREIGN_KEYS = "'FK_TASK_ITEMS_TASK','FK_TASK_FILES_TASK',"
            + "'FK_CONFIG_STAGING_ROWS_TASK','FK_JOBS_TASK','FK_JOB_ITEMS_JOB','FK_VALIDATION_ISSUES_JOB'";

    @Test
    void fullMigrationCreatesAllSixChildForeignKeys() throws Exception {
        String url = dbUrl("fk-present");
        migrateLatest(url);

        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS "
                             + "WHERE CONSTRAINT_TYPE = 'FOREIGN KEY' "
                             + "AND CONSTRAINT_NAME IN (" + CHILD_FOREIGN_KEYS + ")")) {
            rs.next();
            assertThat(rs.getLong(1)).as("V1 基线必须为六个子表建立外键").isEqualTo(6);
        }
    }

    @Test
    void orphanChildRowIsRejectedWithoutDeletingExistingRows() throws Exception {
        String url = dbUrl("orphan");
        migrateLatest(url);

        long taskId;
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO tasks(type, title, current_step) "
                    + "VALUES ('EXPORT', 'fk-guard', 'READY')");
            try (ResultSet rs = s.executeQuery("SELECT id FROM tasks WHERE title = 'fk-guard'")) {
                rs.next();
                taskId = rs.getLong(1);
            }
            s.executeUpdate("INSERT INTO task_files(task_id, def_code, file_type, storage_path) "
                    + "VALUES (" + taskId + ", 'FK_GUARD', 'EXPORT', './target/fk-guard.xlsx')");
        }

        assertThatThrownBy(() -> {
            try (Connection c = DriverManager.getConnection(url, "sa", "");
                 Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO task_files(task_id, def_code, file_type, storage_path) "
                        + "VALUES (999999, 'FK_ORPHAN', 'EXPORT', './target/orphan.xlsx')");
            }
        })
                .isInstanceOfSatisfying(SQLException.class,
                        error -> assertThat(error.getSQLState()).as("FK 拒绝而非静默写入")
                                .isEqualTo("23506"));

        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT COUNT(*), SUM(CASE WHEN task_id = 999999 THEN 1 ELSE 0 END) FROM task_files")) {
            rs.next();
            assertThat(rs.getLong(1)).as("既有合法行不得被删除").isEqualTo(1);
            assertThat(rs.getLong(2)).as("孤儿子行不得落库").isZero();
        }
    }

    private void migrateLatest(String url) {
        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private String dbUrl(String name) {
        return "jdbc:h2:mem:r113-v1-" + name + "-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
    }
}
