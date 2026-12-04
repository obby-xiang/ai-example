package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.kb.KbTools;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具名注册表与<b>实际注册回调</b>的启动一致性校验（F-UNU-04）。
 *
 * <p>锁三件事：① 生产装配（{@code AiTools} + {@code KbTools} 两个 bean 在容器里）时
 * {@link AiToolNames#ALL} 与注册集合必须完全一致；② 表里有、注册没有 ⇒ 启动失败；③ 注册有、表里没有
 * ⇒ 启动失败（否则守卫/披露按名字查表会漂移）。轻装配（无这两个 bean）跳过校验，既有
 * {@code ToolRegistryStartupFailureTest} 的受控替身因此不受影响。
 */
class ToolRegistryNameRegistryConsistencyTest {

	@Test
	void productionToolBeansRequireAllToMatchTheRegisteredCallbacks() {
		ToolRegistry registry = registry(true);
		populate(registry, AiToolNames.ALL.toArray(String[]::new), true);

		assertThatCode(registry::init)
			.as("ALL 与实际注册完全一致 ⇒ 通过")
			.doesNotThrowAnyException();
	}

	@Test
	void declaredNameThatIsNotRegisteredFailsStartup() {
		ToolRegistry registry = registry(true);
		String[] registered = AiToolNames.ALL.stream()
			.filter(name -> !AiToolNames.READ_TOOL_RESULT.equals(name))
			.toArray(String[]::new);
		populate(registry, registered, true);

		assertThatThrownBy(registry::init)
			.as("表里有、注册没有 ⇒ 守卫会拦住一个不存在的工具")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("AiToolNames.ALL")
			.hasMessageContaining(AiToolNames.READ_TOOL_RESULT);
	}

	@Test
	void registeredToolMissingFromTheRegistryFailsStartup() {
		ToolRegistry registry = registry(true);
		String[] registered = new String[AiToolNames.ALL.size() + 1];
		int index = 0;
		for (String name : AiToolNames.ALL) {
			registered[index++] = name;
		}
		registered[index] = "stray_tool";
		populate(registry, registered, true);

		assertThatThrownBy(registry::init)
			.as("注册有、表里没有 ⇒ 守卫/披露按名字查表会漂移")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("undeclared")
			.hasMessageContaining("stray_tool");
	}

	@Test
	void partialToolContextSkipsTheFullSetCheck() {
		ToolRegistry registry = registry(false);
		populate(registry, new String[]{"outcome_tool"}, true);

		assertThatCode(registry::init)
			.as("轻装配没有生产工具 bean ⇒ 不要求全集")
			.doesNotThrowAnyException();
	}

	private static ToolRegistry registry(boolean productionToolBeans) {
		ApplicationContext context = mock(ApplicationContext.class);
		when(context.getBeanDefinitionNames()).thenReturn(new String[0]);
		String[] beanNames = productionToolBeans ? new String[]{"aiTools"} : new String[0];
		when(context.getBeanNamesForType(eq(AiTools.class), eq(false), eq(false))).thenReturn(beanNames);
		String[] kbBeanNames = productionToolBeans ? new String[]{"kbTools"} : new String[0];
		when(context.getBeanNamesForType(eq(KbTools.class), eq(false), eq(false))).thenReturn(kbBeanNames);
		ToolRegistry registry = new ToolRegistry();
		ReflectionTestUtils.setField(registry, "applicationContext", context);
		return registry;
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
