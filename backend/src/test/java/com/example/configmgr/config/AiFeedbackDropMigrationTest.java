package com.example.configmgr.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2：反馈改存 Redis 后的 V8 迁移契约。
 *
 * <p>V1 保持原样（含 {@code ai_feedback} 建表）；V8 在 H2/PG 双方言中逐字节相同且只做
 * {@code DROP TABLE IF EXISTS ai_feedback}。H2 全量迁移到 V8 后表中不再有反馈表。
 */
class AiFeedbackDropMigrationTest {

    private static final Path H2_DIR = Path.of("src/main/resources/db/migration");

    private static final Path PG_DIR = Path.of("src/main/resources/db/postgresql");

    @Test
    void v8DropsFeedbackInBothDialectsAndV1StaysUnchanged() throws Exception {
        Path h2V8 = H2_DIR.resolve("V8__drop_ai_feedback.sql");
        Path pgV8 = PG_DIR.resolve("V8__drop_ai_feedback.sql");

        assertThat(pgV8).isRegularFile();
        assertThat(Files.readString(pgV8, StandardCharsets.UTF_8))
                .isEqualTo(Files.readString(h2V8, StandardCharsets.UTF_8));
        assertThat(Files.readString(h2V8, StandardCharsets.UTF_8).replaceAll("\\s+", " ").toUpperCase())
                .contains("DROP TABLE IF EXISTS AI_FEEDBACK;");

        assertThat(Files.readString(H2_DIR.resolve("V1__schema.sql"), StandardCharsets.UTF_8))
                .as("V1 checksum 不可变：R2 不改建表基线")
                .contains("CREATE TABLE ai_feedback");
        assertThat(Files.readString(PG_DIR.resolve("V1__schema.sql"), StandardCharsets.UTF_8))
                .contains("CREATE TABLE ai_feedback");
    }

    @Test
    void migratingToV8RemovesTheFeedbackTable() {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:r2-v8-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Integer tables = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_NAME = 'AI_FEEDBACK'", Integer.class);
        assertThat(tables).as("V8 后不得再有 ai_feedback 表").isZero();
        Integer applied = jdbc.queryForObject("SELECT COUNT(*) FROM \"flyway_schema_history\" "
                + "WHERE \"version\" = '8' AND \"success\" = TRUE", Integer.class);
        assertThat(applied).as("V8 必须由 Flyway 正常执行").isEqualTo(1);
    }
}
