package com.example.configmgr.ai.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批③ 请求体的<b>双向兼容</b>契约（设计稿 §3.6）。
 *
 * <p>
 * 后端 {@code ObjectMapper} 是全项目唯一静态常量 {@code com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER}，
 * 当前配置 {@code FAIL_ON_UNKNOWN_PROPERTIES=false} ⇒ 未知顶层键被忽略而非拒绝。
 * 因此本类钉死以下行为：
 * <ol>
 * <li>旧前端体（三个键）在<b>新后端</b>上照旧反序列化（新字段为 null，走默认解析链）；</li>
 * <li>新体两个可选块逐键落地；</li>
 * <li>{@code params} 的键集<b>恰为</b>三个（record 组件名即 wire 键，改名 = 旧请求 400）；</li>
 * <li>未知顶层键按当前 mapper 配置被忽略，不改变已识别字段的解析结果。</li>
 * </ol>
 *
 * <p>用裸 {@code ObjectMapper} 而不是 Spring 上下文：要验的正是"同一个 mapper 配置下的行为"。
 */
class AiChatRequestCompatTest {

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	@Test
	void legacyBodyWithoutModelFieldsStillDeserializes() throws Exception {
		AiChatRequest request = this.mapper.readValue("""
				{"sessionId":"s-1","message":"你好","context":{"page":"tasks"}}
				""", AiChatRequest.class);

		assertThat(request.sessionId()).isEqualTo("s-1");
		assertThat(request.message()).isEqualTo("你好");
		assertThat(request.context().page()).isEqualTo("tasks");
		assertThat(request.modelId()).as("旧前端不传 ⇒ null（默认解析链）").isNull();
		assertThat(request.params()).isNull();
	}

	@Test
	void modelIdAndParamsLandOnExactKeys() throws Exception {
		AiChatRequest request = this.mapper.readValue("""
				{"sessionId":"s-1","message":"hi","modelId":"deepseek-pro",
				 "params":{"temperature":0.3,"topP":0.8,"maxTokens":1024}}
				""", AiChatRequest.class);

		assertThat(request.modelId()).isEqualTo("deepseek-pro");
		assertThat(request.params()).isNotNull();
		assertThat(request.params().temperature()).isEqualTo(0.3d);
		assertThat(request.params().topP()).isEqualTo(0.8d);
		assertThat(request.params().maxTokens()).isEqualTo(1024);
	}

	@Test
	void paramsKeySetIsFrozen() {
		List<String> components = Arrays.stream(AiChatRequest.Params.class.getRecordComponents())
			.map(component -> component.getName())
			.toList();

		assertThat(components).as("wire 键 = record 组件名；改名会让旧后端 400")
			.containsExactly("temperature", "topP", "maxTokens");
	}

	@Test
	void canonicalConstructorIsTheOnlyPublicConstructionContract() {
		var publicConstructors = java.util.Arrays.stream(AiChatRequest.class.getConstructors()).toList();

		assertThat(publicConstructors).as("写构造器只保留 9 组件 canonical 一个").hasSize(1);
		assertThat(publicConstructors.getFirst().getParameterTypes()).containsExactly(
				String.class, String.class, AiChatRequest.Context.class, String.class, Long.class,
				AiChatRequest.Params.class, String.class, String.class, Boolean.class);
	}

	@Test
	void unknownTopLevelKeyIsIgnoredByCurrentMapper() throws Exception {
		// 当前 mapper 配置 FAIL_ON_UNKNOWN_PROPERTIES=false：未知键被忽略，已识别字段照常解析。
		AiChatRequest request = this.mapper.readValue(
				"{\"sessionId\":\"s\",\"message\":\"m\",\"surprise\":1}", AiChatRequest.class);

		assertThat(request.sessionId()).isEqualTo("s");
		assertThat(request.message()).isEqualTo("m");
	}

}
