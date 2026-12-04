package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiConfigWriter;
import com.example.configmgr.ai.config.AiConnectionProbe;
import com.example.configmgr.ai.config.AiModelCatalog;
import com.example.configmgr.ai.web.dto.AvailableModelView;
import com.example.configmgr.common.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/ai/models}（批③ 面板的选模型数据源；设计稿 §3.5）。
 *
 * <h2>为什么用新端点而不是复用 {@code /providers}</h2>
 * 见 {@link AiConfigService#availableModels()} 的方法注：面板只要"能选什么"，过滤口径必须只有一份。
 *
 * <h2>键集即契约</h2>
 * 本响应由后端 {@link AvailableModelView} 唯一定义；这里直接断言<b>序列化后的精确键集</b>，
 * 防止多键/少键回归（尤其已删除的 {@code supportsVision} 不得重新出现），而不是只在类型层面自证。
 */
class AiModelsEndpointTest {

	private final AiConfigService configService = mock(AiConfigService.class);

	@Test
	void modelsEndpointReturnsOnlyUsableModels() throws Exception {
		when(this.configService.availableModels()).thenReturn(List.of(
				new AiConfigService.AvailableModel(7L, "deepseek", "DeepSeek", "deepseek-flash", "Flash", true,
						false, 128000, 8192, true),
				new AiConfigService.AvailableModel(7L, "deepseek", "DeepSeek", "deepseek-pro", "Pro", false,
						true, 128000, 8192, false)));

		ApiResponse<List<AvailableModelView>> response = controller().models();

		assertThat(response.isSuccess()).isTrue();
		assertThat(response.getData()).hasSize(2);
		assertThat(response.getData().get(0).modelId()).isEqualTo("deepseek-flash");
		assertThat(response.getData().get(1).supportsToolCalling()).as("能力位随行返回（面板据此出降级黄条）").isFalse();
		assertThat(response.getData().get(0).isDefault()).isTrue();
	}

	@Test
	void wireKeySetIsFrozen() throws Exception {
		when(this.configService.availableModels()).thenReturn(List.of(
				new AiConfigService.AvailableModel(7L, "deepseek", "DeepSeek", "deepseek-flash", "Flash", true,
						false, 128000, 8192, true)));
		com.fasterxml.jackson.databind.ObjectWriter mapper =
				com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writer().without(SerializationFeature.FAIL_ON_EMPTY_BEANS);

		String json = mapper.writeValueAsString(controller().models().getData().get(0));
		JsonNode node = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readTree(json);
		Set<String> keys = new HashSet<>();
		node.fieldNames().forEachRemaining(keys::add);

		assertThat(keys).containsExactlyInAnyOrder("providerId", "providerCode", "providerName", "modelId",
				"displayName", "supportsToolCalling", "supportsReasoning", "maxContext", "maxOutput", "isDefault");
		assertThat(keys).as("已删除的视觉能力不得重新出现在 wire 契约中").doesNotContain("supportsVision");
	}

	@Test
	void emptyWhenNothingIsUsable() {
		when(this.configService.availableModels()).thenReturn(List.of());

		ApiResponse<List<AvailableModelView>> response = controller().models();

		assertThat(response.isSuccess()).as("没有可用模型是<b>状态</b>不是错误：空数组，不是 500").isTrue();
		assertThat(response.getData()).isEmpty();
	}

	private AiConfigController controller() {
		return new AiConfigController(this.configService, mock(AiConfigWriter.class), mock(AiConnectionProbe.class),
				mock(AiModelCatalog.class));
	}

}
