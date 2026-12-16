package com.example.configmgr.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 1：赞踩反馈全链删除后的迁移基线契约。
 *
 * <p>H2/PostgreSQL 两个方言的当前迁移集都到 V7 为止，不再存在 V8 反馈删除迁移；
 * 全新 H2 基线直接执行 Flyway 迁移到 V7，全程不创建 {@code ai_feedback}；PostgreSQL 侧为
 * 迁移文件与 V1 内容的静态文件契约检查（不连接真实 PostgreSQL）。
 */
class AiFeedbackSchemaRemovalTest {

    private static final Path H2_DIR = Path.of("src/main/resources/db/migration");

    private static final Path PG_DIR = Path.of("src/main/resources/db/postgresql");

    @Test
    void bothDialectBaselinesReachV7WithoutFeedbackArtifacts() throws Exception {
        List<String> h2Versions = versions(H2_DIR);
        List<String> pgVersions = versions(PG_DIR);

        assertThat(h2Versions).containsExactly("1", "2", "3", "4", "5", "6", "7");
        assertThat(pgVersions).containsExactlyElementsOf(h2Versions);
        assertThat(sqlFiles(H2_DIR)).noneMatch(name -> name.contains("feedback") || name.startsWith("V8__"));
        assertThat(sqlFiles(PG_DIR)).noneMatch(name -> name.contains("feedback") || name.startsWith("V8__"));

        for (Path v1 : List.of(H2_DIR.resolve("V1__schema.sql"), PG_DIR.resolve("V1__schema.sql"))) {
            String sql = Files.readString(v1, StandardCharsets.UTF_8).toLowerCase();
            assertThat(sql).as("%s 不得再包含 ai_feedback 表/索引定义", v1)
                    .doesNotContain("ai_feedback");
        }
    }

    @Test
    void freshH2BaselineMigratesToV7AndNeverCreatesFeedbackTable() {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:feedback-removed-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Integer tables = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_NAME = 'AI_FEEDBACK'", Integer.class);
        assertThat(tables).as("全新 H2 基线不得创建 ai_feedback 表").isZero();
        List<String> applied = jdbc.queryForList("SELECT \"version\" FROM \"flyway_schema_history\" "
                + "WHERE \"version\" IS NOT NULL AND \"success\" = TRUE ORDER BY \"installed_rank\"", String.class);
        assertThat(applied).as("全新 H2 基线应停到 V7").containsExactly("1", "2", "3", "4", "5", "6", "7");
        Integer v8 = jdbc.queryForObject("SELECT COUNT(*) FROM \"flyway_schema_history\" "
                + "WHERE \"version\" = '8'", Integer.class);
        assertThat(v8).as("V8 迁移必须已删除").isZero();
    }

    @Test
    void postgresqlStaticBaselineFilesReachV7AndExcludeFeedbackTableWithoutLiveDatabase() throws Exception {
        List<String> pgVersions = versions(PG_DIR);
        assertThat(pgVersions).as("PostgreSQL 方言静态迁移文件版本集合").containsExactly("1", "2", "3", "4", "5", "6", "7");
        String v1 = readLower(PG_DIR.resolve("V1__schema.sql"));
        assertThat(v1).as("PostgreSQL V1 静态基线不得包含 ai_feedback").doesNotContain("ai_feedback");
    }

    private static List<String> sqlFiles(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> file.getFileName().toString())
                    .filter(name -> !name.startsWith("."))
                    .sorted()
                    .toList();
        }
    }

    private static List<String> versions(Path dir) throws Exception {
        return sqlFiles(dir).stream()
                .map(name -> name.substring(1, name.indexOf("__")))
                .sorted((a, b) -> Integer.compare(Integer.parseInt(a), Integer.parseInt(b)))
                .toList();
    }

    private static String readLower(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).toLowerCase();
        } catch (Exception ex) {
            throw new IllegalStateException("无法读取迁移文件：" + file, ex);
        }
    }
}
