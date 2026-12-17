package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具名注册表与<b>实际注册回调</b>的启动一致性校验（F-UNU-04）。
 *
 * <p>锁三件事：① 两个生产工具都在（{@code AiTools} + {@code KbTools}）时
 * {@link AiToolNames#ALL} 与注册集合必须完全一致；② 表里有、注册没有 ⇒ 启动失败；③ 注册有、表里没有
 * ⇒ 启动失败（否则守卫/披露按名字查表会漂移）。轻装配（只有 {@code AiTools}、无 {@code KbTools}）
 * 跳过校验。测试保留手工 Map 夹具并直接调用一致性校验，避免 init 扫描补全工具；生产完整装配由
 * {@code ToolDefinitionConvergenceTest} 验证。
 */
class ToolRegistryNameRegistryConsistencyTest {

	@Test
	void productionToolBeansRequireAllToMatchTheRegisteredCallbacks() {
		ToolRegistry registry = registryWithProductionTools();
		populate(registry, AiToolNames.ALL.toArray(String[]::new), true);

		assertThatCode(registry::assertNameRegistryConsistency)
			.as("ALL 与实际注册完全一致 ⇒ 通过")
			.doesNotThrowAnyException();
	}

	@Test
	void declaredNameThatIsNotRegisteredFailsStartup() {
		ToolRegistry registry = registryWithProductionTools();
		String[] registered = AiToolNames.ALL.stream()
			.filter(name -> !AiToolNames.READ_TOOL_RESULT.equals(name))
			.toArray(String[]::new);
		populate(registry, registered, true);

		assertThatThrownBy(registry::assertNameRegistryConsistency)
			.as("表里有、注册没有 ⇒ 守卫会拦住一个不存在的工具")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("AiToolNames.ALL")
			.hasMessageContaining(AiToolNames.READ_TOOL_RESULT);
	}

	@Test
	void registeredToolMissingFromTheRegistryFailsStartup() {
		ToolRegistry registry = registryWithProductionTools();
		String[] registered = new String[AiToolNames.ALL.size() + 1];
		int index = 0;
		for (String name : AiToolNames.ALL) {
			registered[index++] = name;
		}
		registered[index] = "stray_tool";
		populate(registry, registered, true);

		assertThatThrownBy(registry::assertNameRegistryConsistency)
			.as("注册有、表里没有 ⇒ 守卫/披露按名字查表会漂移")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("undeclared")
			.hasMessageContaining("stray_tool");
	}

	@Test
	void partialToolContextSkipsTheFullSetCheck() {
		ToolRegistry registry = new ToolRegistry(mock(AiTools.class));
		populate(registry, new String[]{"outcome_tool"}, true);

		assertThatCode(registry::assertNameRegistryConsistency)
			.as("轻装配只有 AiTools、无 KbTools ⇒ 不要求全集")
			.doesNotThrowAnyException();
	}

	private static ToolRegistry registryWithProductionTools() {
		return new ToolRegistry(mock(AiTools.class), mock(KbTools.class));
	}

	@SuppressWarnings("unchecked")
	private static void populate(ToolRegistry registry, String[] names, boolean withScope) {
		Map<String, ToolMeta> metadata = (Map<String, ToolMeta>) ReflectionTestUtils.getField(registry, "metaMap");
		Map<String, ToolCallback> callbacks = (Map<String, ToolCallback>) ReflectionTestUtils.getField(registry, "callbackMap");
		for (String name : names) {
			ToolMeta meta = new ToolMeta();
			meta.setName(name);
			meta.setScopePatterns(withScope ? new String[]{"*"} : new String[0]);
			meta.setRiskLevel(ToolMeta.RiskLevel.READ);
			meta.setChannel(ToolMeta.Channel.BACKEND);
			metadata.put(name, meta);
			ToolDefinition definition = mock(ToolDefinition.class);
			when(definition.name()).thenReturn(name);
			ToolCallback callback = mock(ToolCallback.class);
			when(callback.getToolDefinition()).thenReturn(definition);
			callbacks.put(name, callback);
		}
	}

}
