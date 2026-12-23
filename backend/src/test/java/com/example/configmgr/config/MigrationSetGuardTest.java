package com.example.configmgr.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 迁移集的<b>静态</b>守卫（当前基线 = V1–V12）。
 *
 * <h2>守什么</h2>
 * <ol>
 * <li><b>H2/Dialect 当前基线指纹</b>：项目尚未上线，{@code V1__schema.sql} 是当前可修改基线，
 * 当前内容由指纹钉住；{@code V2__ai_model_request_extra_body.sql} 及后续 V2–V12 为稳定迁移，
 * 不得改字节。指纹按行尾归一后的字节计算（Windows CRLF / Linux LF 不假红）。</li>
 * <li><b>两目录版本完整对齐且无同号冲突</b>：{@code db/migration} 与 {@code db/postgresql}
 * 的版本集合必须逐一对齐、每个版本号只出现一次；文件必须都是 {@code V<number>__*.sql}。
 * 当前版本集合固定为 V1–V12，用通用版本/命名守卫覆盖。</li>
 * <li><b>方言差异只允许 CLOB→TEXT</b>：V1、V10 与 V11 除该类型替换与注释/空白外必须与 H2 一致；
 * 其余迁移（当前 V2、V9、V12）两侧<b>逐字节相同</b>。</li>
 * <li><b>V2 extra body 结构与表保留</b>：V2 只对 {@code ai_model} 追加
 * {@code request_extra_body TEXT}，且实体映射仍在。</li>
 * <li><b>PG profile 只跑方言副本且不 baseline</b>：{@code locations=classpath:db/postgresql}、
 * {@code baseline-on-migrate=false}。</li>
 * </ol>
 */
class MigrationSetGuardTest {

	/** H2 侧基线/稳定迁移的当前指纹（V1 当前基线可改并同步本表；V2 起稳定不可改）。 */
	private static final Map<String, String> PINNED_H2_FINGERPRINTS = new LinkedHashMap<>();

	static {
		PINNED_H2_FINGERPRINTS.put("V1__schema.sql",
				// 删除任务表 ai_create_run/ai_create_key 列与唯一约束后的当前 H2 V1 基线指纹。
				"5800fd2618e7275dd78b74594cc929529efb712eb069f999c4fc24184ac786cd");
		PINNED_H2_FINGERPRINTS.put("V2__ai_model_request_extra_body.sql",
				"0f471934069c4f900d971706846062f99e51e0ff8acd56a0ddfff2bc8b23aa18");
	}

	private static final Path BACKEND = backendRoot();

	private static final Path H2_DIR = BACKEND.resolve("src/main/resources/db/migration");

	private static final Path PG_DIR = BACKEND.resolve("src/main/resources/db/postgresql");

	private static final Path ENTITY = BACKEND.resolve(
			"src/main/java/com/example/configmgr/ai/config/db/AiProviderModel.java");

	private static final String V1 = "V1__schema.sql";

	private static final String V2 = "V2__ai_model_request_extra_body.sql";

	private static final String V10 = "V10__precheck_reference_values.sql";

	private static final String V11 = "V11__task_file_unmatched_files.sql";

	private static final String V12 = "V12__drop_task_review_import_job_ids.sql";

	@Test
	void h2CurrentBaselineV1AndStableV2MatchPinnedFingerprints() throws Exception {
		for (Map.Entry<String, String> pinned : PINNED_H2_FINGERPRINTS.entrySet()) {
			Path file = H2_DIR.resolve(pinned.getKey());
			assertThat(file).as("迁移文件必须存在且不得改名：%s", pinned.getKey()).isRegularFile();
			assertThat(sha256(file))
					.as("%s 当前指纹必须与守卫表一致（V1 当前基线同步修改，V2 起稳定不可改）", pinned.getKey())
					.isEqualTo(pinned.getValue());
		}
	}

	@Test
	void h2AndPgVersionSetsAlignExactlyOnce() {
		List<String> h2Versions = rawVersions(H2_DIR);
		List<String> pgVersions = rawVersions(PG_DIR);

		assertThat(sqlFiles(H2_DIR)).as("H2 目录只放 SQL 迁移（当前基线无 Java 迁移）")
				.allMatch(name -> name.matches("V\\d+__.*\\.sql"));
		assertThat(sqlFiles(PG_DIR)).as("PG 目录只放 SQL 迁移")
				.allMatch(name -> name.matches("V\\d+__.*\\.sql"));

		assertThat(h2Versions).as("H2 版本号不得重复（同号冲突会让 Flyway 启动失败）")
				.doesNotHaveDuplicates();
		assertThat(pgVersions).as("PG 版本号不得重复").doesNotHaveDuplicates();
		assertThat(h2Versions).as("当前 H2 基线").containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
		assertThat(pgVersions).as("两目录版本完整对齐：PG 不得缺号/多号")
				.containsExactlyElementsOf(h2Versions);
	}

	@Test
	void onlyV1AdaptsClobToTextAndV2IsByteIdentical() throws Exception {
		String h2Raw = Files.readString(H2_DIR.resolve(V1), StandardCharsets.UTF_8);
		String pgRaw = Files.readString(PG_DIR.resolve(V1), StandardCharsets.UTF_8);
		assertThat(h2Raw).as("H2 形态的 CLOB 是既有事实，不改").contains("CLOB");
		assertThat(stripComments(pgRaw)).as("PG 没有 CLOB 类型，V1 方言副本必须是 TEXT")
				.doesNotContain("CLOB");
		assertThat(normalizedSql(pgRaw))
				.as("V1 除 CLOB→TEXT（及注释/空白）外必须与 H2 一致")
				.isEqualTo(normalizedSql(h2Raw.replace("CLOB", "TEXT")));

		Path h2V2 = H2_DIR.resolve(V2);
		Path pgV2 = PG_DIR.resolve(V2);
		assertThat(Files.readAllBytes(pgV2))
				.as("V2 无方言差异 ⇒ 两侧必须逐字节相同")
				.isEqualTo(Files.readAllBytes(h2V2));
	}

	@Test
	void v10CreatesPrecheckReferenceIndexWithDialectClobToText() throws Exception {
		String h2Raw = Files.readString(H2_DIR.resolve(V10), StandardCharsets.UTF_8);
		String pgRaw = Files.readString(PG_DIR.resolve(V10), StandardCharsets.UTF_8);
		assertThat(h2Raw).as("H2 field_value 使用无损 CLOB").contains("field_value   CLOB");
		assertThat(stripComments(pgRaw)).as("PG 没有 CLOB 类型，V10 方言副本必须是 TEXT")
				.doesNotContain("CLOB");
		assertThat(normalizedSql(pgRaw))
				.as("V10 除 CLOB→TEXT（及注释/空白）外必须与 H2 一致")
				.isEqualTo(normalizedSql(h2Raw.replace("CLOB", "TEXT")));

		String normalized = normalizedSql(h2Raw);
		assertThat(normalized).as("临时引用索引表结构完整")
				.contains("CREATE TABLE precheck_reference_values")
				.contains("job_id BIGINT NOT NULL")
				.contains("task_id BIGINT NOT NULL")
				.contains("source_type VARCHAR(16) NOT NULL")
				.contains("source_row_id BIGINT NOT NULL")
				.contains("def_code VARCHAR(64) NOT NULL")
				.contains("field_code VARCHAR(64) NOT NULL")
				.contains("field_value CLOB NOT NULL")
				.contains("created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP")
				.contains("UNIQUE (job_id, source_type, source_row_id, field_code)")
				.contains("CREATE INDEX idx_precheck_ref_lookup ON precheck_reference_values(job_id, def_code, field_code)")
				.contains("CREATE INDEX idx_precheck_ref_task ON precheck_reference_values(task_id)")
				.contains("FOREIGN KEY (job_id) REFERENCES jobs (id) ON DELETE CASCADE")
				.contains("FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE");
	}

	@Test
	void v11AddsTaskFileUnmatchedJsonWithDialectClobToText() throws Exception {
		String h2Raw = Files.readString(H2_DIR.resolve(V11), StandardCharsets.UTF_8);
		String pgRaw = Files.readString(PG_DIR.resolve(V11), StandardCharsets.UTF_8);
		assertThat(h2Raw).as("H2 task_files 重放事实列使用 CLOB").contains("unmatched_files_json CLOB");
		assertThat(stripComments(pgRaw)).as("PG 没有 CLOB 类型，V11 方言副本必须是 TEXT")
				.doesNotContain("CLOB");
		assertThat(normalizedSql(pgRaw))
				.as("V11 除 CLOB→TEXT（及注释/空白）外必须与 H2 一致")
				.isEqualTo(normalizedSql(h2Raw.replace("CLOB", "TEXT")));
	}

	@Test
	void v12DropsTaskReviewImportJobIdsWithMatchingDialects() throws Exception {
		String h2Raw = Files.readString(H2_DIR.resolve(V12), StandardCharsets.UTF_8);
		String pgRaw = Files.readString(PG_DIR.resolve(V12), StandardCharsets.UTF_8);
		assertThat(normalizedSql(pgRaw))
				.as("V12 无方言差异 ⇒ PG 与 H2 除注释/空白外结构必须一致")
				.isEqualTo(normalizedSql(h2Raw));
		assertThat(normalizedSql(h2Raw))
				.as("V12 同时删除 reviewImportJobId 与 rejectedImportJobId 两列")
				.contains("ALTER TABLE tasks DROP COLUMN rejected_import_job_id")
				.contains("ALTER TABLE tasks DROP COLUMN review_import_job_id");
	}

	@Test
	void v2ExtraBodyMigrationKeepsAiModelTableAndEntityMapping() throws Exception {
		String h2V2 = Files.readString(H2_DIR.resolve(V2), StandardCharsets.UTF_8);
		String pgV2 = Files.readString(PG_DIR.resolve(V2), StandardCharsets.UTF_8);
		for (String sql : List.of(h2V2, pgV2)) {
			String normalized = normalizedSql(sql);
			assertThat(normalized).as("V2 只对 ai_model 追加请求扩展列")
					.contains("ALTER TABLE ai_model ADD COLUMN IF NOT EXISTS request_extra_body TEXT");
			assertThat(normalized.toUpperCase())
					.as("V2 是 additive 迁移：不得 DROP/TRUNCATE 既有结构")
					.doesNotContain("DROP TABLE")
					.doesNotContain("DROP COLUMN")
					.doesNotContain("TRUNCATE");
		}
		assertThat(ENTITY).as("ai_model 实体映射必须存在").isRegularFile();
		String entity = Files.readString(ENTITY, StandardCharsets.UTF_8);
		assertThat(entity).as("实体仍映射 ai_model 表").contains("@Table(name = \"ai_model\"");
		assertThat(entity).as("实体仍映射 request_extra_body 列")
				.contains("@Column(name = \"request_extra_body\"");
	}

	@Test
	void postgresProfilePinsTheDialectMigrationSetAndDisablesBaseline() throws Exception {
		var loader = new org.springframework.boot.env.YamlPropertySourceLoader();
		var sources = loader.load("pg", new org.springframework.core.io.ClassPathResource("application-postgresql.yml"));
		assertThat(sources).isNotEmpty();
		var source = sources.get(0);
		assertThat(source.getProperty("spring.flyway.locations"))
				.as("PG profile 必须只跑 db/postgresql 方言副本（不能与 db/migration 并列）")
				.isEqualTo("classpath:db/postgresql");
		assertThat(source.getProperty("spring.flyway.baseline-on-migrate"))
				.as("生产库不得静默 baseline（迁移未真正执行却记成功）").isEqualTo(false);
	}

	// ---------- helpers ----------

	/**
	 * 定位 backend 目录：兼容从 backend 目录运行（Maven/IDE 常规）与从仓库根运行两种 cwd。
	 */
	private static Path backendRoot() {
		List<Path> candidates = new ArrayList<>();
		candidates.add(Path.of("."));
		candidates.add(Path.of("backend"));
		for (Path candidate : candidates) {
			if (Files.isDirectory(candidate.resolve("src/main/resources/db/migration"))) {
				return candidate.toAbsolutePath().normalize();
			}
		}
		throw new AssertionError("无法定位 backend/src/main/resources/db/migration（cwd="
				+ Path.of(".").toAbsolutePath().normalize() + "）");
	}

	private static List<String> sqlFiles(Path dir) {
		try (Stream<Path> files = Files.list(dir)) {
			return files.filter(Files::isRegularFile)
					.map(file -> file.getFileName().toString())
					.filter(name -> !name.startsWith("."))
					.sorted()
					.toList();
		}
		catch (IOException ex) {
			throw new AssertionError("无法读取迁移目录：" + dir.toAbsolutePath(), ex);
		}
	}

	/** 目录里的版本号（{@code V3__x.sql} → {@code "3"}），<b>不去重</b>，按数值排序 —— 让同号冲突现形。 */
	private static List<String> rawVersions(Path dir) {
		return sqlFiles(dir).stream()
				.map(name -> name.substring(1, name.indexOf("__")))
				.sorted((a, b) -> Integer.compare(Integer.parseInt(a), Integer.parseInt(b)))
				.toList();
	}

	/**
	 * 整段 SQL 的归一化文本：去注释（行首与行内 {@code --}）、行尾归一、空白折叠。
	 * V1 两侧的注释/格式可以不同；调用方先做 CLOB→TEXT，其余字符差异必须现形。
	 */
	private static String normalizedSql(String sql) {
		return sql.replace("\r\n", "\n")
				.replaceAll("--[^\n]*", "")
				.replaceAll("\\s+", " ")
				.trim();
	}

	private static String sha256(Path file) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalizedBytes(file));
		return HexFormat.of().formatHex(digest);
	}

	/** 行尾归一化后的字节（CRLF → LF），避免同一份迁移在两平台算出两个指纹。 */
	private static byte[] normalizedBytes(Path file) throws Exception {
		String text = Files.readString(file, StandardCharsets.UTF_8);
		return text.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
	}

	/** 去掉整行 {@code --} 注释（方言说明文字里会提到 CLOB，不该干扰结构断言）。 */
	private static String stripComments(String sql) {
		return sql.lines()
				.filter(line -> !line.trim().startsWith("--"))
				.reduce(new StringBuilder(), (sb, line) -> sb.append(line).append('\n'), StringBuilder::append)
				.toString();
	}

}
