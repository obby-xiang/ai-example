package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiConfigWriter;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.db.AiProviderModel;
import com.example.configmgr.ai.web.dto.AvailableModelView;
import com.example.configmgr.ai.web.dto.ModelView;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Task 2 能力配置清理的契约：持久化、DTO、写入命令、服务能力查询、快照、错误码链与前端类型/文案
 * 均不得再携带 supportsToolCalling / supportsReasoning / supportsVision / reasoningReplayEnabled /
 * AI_REASONING_REPLAY_MISSING；新建库迁移到 V7 后 ai_model 不含三列。
 */
class CapabilityRemovalContractTest {

	private static final List<String> REMOVED_CAPABILITY_NAMES = List.of("supportsToolCalling", "supportsReasoning",
			"supportsVision");

	private static final List<String> REMOVED_SNAKE_CASE_COLUMNS = List.of("supports_tool_calling", "supports_reasoning",
			"supports_vision");

	@Test
	void providerAndModelSurfacesHaveNoCapabilityFields() {
		for (Class<?> type : List.of(ModelView.class, AvailableModelView.class, AiConfigService.AvailableModel.class,
				AiConfigService.ChatTarget.class, AiConfigWriter.ModelCommand.class)) {
			assertThat(recordComponents(type)).as(type.getSimpleName() + " 不得携带能力字段")
				.doesNotContainAnyElementsOf(REMOVED_CAPABILITY_NAMES);
		}
		assertThat(Arrays.stream(AiProviderModel.class.getDeclaredFields()).map(java.lang.reflect.Field::getName))
			.as("实体不得再声明能力字段")
			.doesNotContainAnyElementsOf(REMOVED_CAPABILITY_NAMES);
		assertThat(Arrays.stream(AiConfigService.class.getDeclaredMethods()).map(java.lang.reflect.Method::getName))
			.as("配置服务不得再暴露能力位查询")
			.doesNotContain("supportsToolCalling", "isToolCallingSupported", "supportsReasoning");
		assertThat(Arrays.stream(com.example.configmgr.ai.config.AiProviderRegistry.class.getDeclaredMethods())
			.map(java.lang.reflect.Method::getName))
			.as("注册表不得再暴露能力位查询")
			.doesNotContain("supportsToolCalling");
	}

	@Test
	void schemaResourcesAndFreshH2DatabaseReachV7WithoutCapabilityColumns() throws Exception {
		for (String resource : List.of("db/migration/V1__schema.sql", "db/postgresql/V1__schema.sql")) {
			String sql = new ClassPathResource(resource).getContentAsString(StandardCharsets.UTF_8);
			assertThat(sql).as(resource + " 不得再声明能力列").doesNotContain(REMOVED_SNAKE_CASE_COLUMNS);
		}

		String url = "jdbc:h2:mem:capability-removal-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
		DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
		dataSource.setDriverClassName("org.h2.Driver");
		Flyway flyway = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load();
		flyway.migrate();
		assertThat(flyway.info().current().getVersion().getVersion()).as("全新库必须迁移到 V7").isEqualTo("7");
		JdbcTemplate jdbc = new JdbcTemplate(dataSource);
		List<String> columns = jdbc.queryForList(
				"SELECT LOWER(COLUMN_NAME) FROM INFORMATION_SCHEMA.COLUMNS WHERE LOWER(TABLE_NAME) = 'ai_model'",
				String.class);
		assertThat(columns).as("V7 的 ai_model 不得残留三列能力字段")
			.doesNotContain(REMOVED_SNAKE_CASE_COLUMNS.toArray(String[]::new))
			.contains("model_id", "max_context", "max_output", "request_extra_body", "enabled", "is_default");
	}

	@Test
	void snapshotSerializationAndViewsHaveNoReasoningReplayEnabled() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);

		assertThat(json).as("快照 JSON 不得再序列化 reasoningReplayEnabled").doesNotContain("reasoningReplayEnabled");
		assertThat(snapshot.asMap()).as("快照取证视图不得再输出 reasoningReplayEnabled")
			.doesNotContainKey("reasoningReplayEnabled");
		assertThat(Arrays.stream(RunSnapshot.class.getDeclaredFields()).map(java.lang.reflect.Field::getName))
			.as("RunSnapshot 不得再声明 frozen replay 字段")
			.doesNotContain("reasoningReplayEnabled");
	}

	@Test
	void reasoningReplayMissingErrorChainAndFrontendTypesAndCopyAreRemoved() throws Exception {
		assertThat(catchThrowable(() -> Class.forName("com.example.configmgr.ai.memory.ReasoningReplayMissingException")))
			.as("ReasoningReplayMissingException 必须删除").isInstanceOf(ClassNotFoundException.class);
		assertThat(ReflectionUtils.findField(ErrorCodes.class, "AI_REASONING_REPLAY_MISSING")).isNull();
		assertThat(ErrorCodes.ALL).doesNotContain("AI_REASONING_REPLAY_MISSING");
		for (String resource : List.of("messages_zh.properties", "messages_en.properties")) {
			String messages = new ClassPathResource(resource).getContentAsString(StandardCharsets.UTF_8);
			assertThat(messages).as(resource + " 不得再保留废弃错误码文案")
				.doesNotContain("AI_REASONING_REPLAY_MISSING");
		}

		String apiTypes = readFrontend("src/types/api.ts");
		assertThat(apiTypes).doesNotContain("AI_REASONING_REPLAY_MISSING");
		String aiConfigApi = readFrontend("src/api/aiConfig.ts");
		assertThat(aiConfigApi).doesNotContain("supportsToolCalling", "supportsReasoning", "supportsVision");
		String settingsView = readFrontend("src/views/AiSettingsView.vue");
		assertThat(settingsView).doesNotContain("supportsToolCalling", "supportsReasoning", "supportsVision");
		String settingsCopy = readFrontend("src/constants/ai-settings-copy.ts");
		assertThat(settingsCopy).doesNotContain("toolCalling", "MODEL_TOOLCALL_UNSUPPORTED");
		for (String locale : List.of("zh-CN", "en-US")) {
			JsonNode settings = AiJsonUtils.OBJECT_MAPPER
				.readTree(readFrontend("src/locales/" + locale + ".json")).path("ai").path("settings");
			assertThat(settings.path("copy").has("toolCalling")).as(locale + " 不得再保留工具调用开关文案").isFalse();
			assertThat(settings.path("copy").has("reasoning")).as(locale + " 不得再保留推理开关文案").isFalse();
			assertThat(settings.path("errors").has("MODEL_TOOLCALL_UNSUPPORTED"))
				.as(locale + " 不得再保留不支持工具调用错误文案").isFalse();
			String fallback = settings.path("copy").path("envFallbackBody").asText();
			assertThat(fallback).doesNotContain("Tool calling and reasoning stay off", "工具调用与推理默认关闭");
		}
	}

	private static List<String> recordComponents(Class<?> type) {
		return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
	}

	private static String readFrontend(String relative) throws Exception {
		for (Path root : List.of(Path.of("."), Path.of(".."))) {
			Path direct = root.resolve("frontend").resolve(relative);
			if (Files.isRegularFile(direct)) {
				return Files.readString(direct, StandardCharsets.UTF_8);
			}
		}
		throw new AssertionError("未找到 frontend/" + relative + " (cwd=" + Path.of(".").toAbsolutePath() + ")");
	}
}
