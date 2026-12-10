package com.example.configmgr.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG 方言 SQL 的**契约**守卫（本机能确定的部分；真实 PG 执行留 CI）。
 *
 * <p>重点守 V1 基线的子表外键：六个 FK 必须在两方言中都以相同名称、引用列和级联语义声明，
 * 而不是散落在已删除的 V6 增量迁移里。V5/V6 为双方言逐字节副本。
 *
 * <p>这是纯文件级断言（不连库）：真实约束的创建与孤儿拒绝行为由
 * {@link com.example.configmgr.task.TaskChildFkMigrationTest} 在 H2 上执行验证；
 * 真实 PG 上的执行仍见交付报告的 CI 未验证项。
 */
class PostgresMigrationSqlContractTest {

	private static final Path PG_DIR = Path.of("src/main/resources/db/postgresql");

	@Test
	void v5DropsLegacyTaskItemConditionJsonOnPostgres() throws IOException {
		Path h2 = Path.of("src/main/resources/db/migration/V5__drop_task_item_condition_json.sql");
		Path postgres = PG_DIR.resolve("V5__drop_task_item_condition_json.sql");

		assertThat(postgres).isRegularFile();
		assertThat(Files.readString(postgres, StandardCharsets.UTF_8))
				.isEqualTo(Files.readString(h2, StandardCharsets.UTF_8));
		assertThat(Files.readString(postgres, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim())
				.isEqualTo("ALTER TABLE task_items DROP COLUMN condition_json;");
	}

	@Test
	void v6DropsEmptyLengthReasoningRecoveryOnBothDialects() throws IOException {
		Path h2 = Path.of("src/main/resources/db/migration/V6__drop_ai_model_empty_length_reasoning_recovery.sql");
		Path postgres = PG_DIR.resolve("V6__drop_ai_model_empty_length_reasoning_recovery.sql");

		assertThat(h2).isRegularFile();
		assertThat(postgres).isRegularFile();
		assertThat(Files.readString(postgres, StandardCharsets.UTF_8))
				.isEqualTo(Files.readString(h2, StandardCharsets.UTF_8));
		assertThat(Files.readString(postgres, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim())
				.isEqualTo("ALTER TABLE ai_model DROP COLUMN empty_length_reasoning_recovery;");
	}

	@Test
	void v1DeclaresAllChildTableForeignKeysOnBothDialects() throws IOException {
		String h2 = normalized(Files.readString(
				Path.of("src/main/resources/db/migration/V1__schema.sql"), StandardCharsets.UTF_8));
		String postgres = normalized(Files.readString(PG_DIR.resolve("V1__schema.sql"),
				StandardCharsets.UTF_8));

		for (String fk : List.of(
				"ALTER TABLE task_items ADD CONSTRAINT fk_task_items_task"
						+ " FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE",
				"ALTER TABLE task_files ADD CONSTRAINT fk_task_files_task"
						+ " FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE",
				"ALTER TABLE config_staging_rows ADD CONSTRAINT fk_config_staging_rows_task"
						+ " FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE",
				"ALTER TABLE jobs ADD CONSTRAINT fk_jobs_task"
						+ " FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE",
				"ALTER TABLE job_items ADD CONSTRAINT fk_job_items_job"
						+ " FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE",
				"ALTER TABLE validation_issues ADD CONSTRAINT fk_validation_issues_job"
						+ " FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE")) {
			assertThat(h2).as("H2 V1 必须声明子表外键：%s", fk).contains(fk);
			assertThat(postgres).as("PG V1 必须声明子表外键：%s", fk).contains(fk);
		}
	}

	// ---------- helpers ----------

	private static String normalized(String sql) {
		return sql.replaceAll("\\s+", " ").trim();
	}

}
