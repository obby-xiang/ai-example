package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P01-G3：{@code ResilientChatService} 中"空归一 / 空安全相等"替换后的逐值语义锁。
 *
 * <p>
 * 被覆盖的方法都是私有实现细节，测试按仓库既有约定用 {@link ReflectionTestUtils#invokeMethod}
 * 直接驱动真实产品方法（不是复制一份同义判断），只锁"替换前后逐值等价、原 null 守卫仍在"。
 */
class ResilientUtilityBranchesTest {

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final RunStore store = mock(RunStore.class);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final MessageSource messageSource = mock(MessageSource.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime", null, null,
			mock(org.springframework.ai.chat.model.ChatModel.class),
			mock(org.springframework.ai.chat.client.ChatClient.class));

	private final ResilientChatService service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry,
			mock(ChatMemory.class), this.codec, this.store, mock(RunRegistry.class), mock(ToolRegistry.class),
			mock(ContextBuilder.class), mock(AiSessionService.class), this.properties,
			mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));

	@AfterEach
	void resetLocale() {
		LocaleContextHolder.resetLocaleContext();
	}

	// ── C23：纠正段交接 ────────────────────────────────────────────────────────

	/**
	 * 非空在飞工具列表 ⇒ 直接按快照前缀交接（不再扫描历史），待写段为空；
	 * 空列表 ⇒ 继续历史扫描，历史里没有已落前缀时待写段就是前缀。两条文本结果不同。
	 */
	@Test
	void correctionResumeSkipsHistoryScanOnlyWhenInFlightCallsRemain() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-g3-correction");
		snapshot.setSessionId("s-g3-correction");
		snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
				java.util.Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());
		List<Message> history = List.of(new UserMessage("导出"));

		snapshot.setInFlightToolCalls(List.of(pending("call-1", PendingToolCall.PENDING)));
		Object withInFlight = ReflectionTestUtils.invokeMethod(this.service, "correctionResume", snapshot, history);

		snapshot.setInFlightToolCalls(List.of());
		Object withoutInFlight = ReflectionTestUtils.invokeMethod(this.service, "correctionResume", snapshot, history);

		assertThat(component(withInFlight, "fullText")).isEqualTo("前缀");
		assertThat(component(withInFlight, "pendingSegment")).as("在飞工具未结算 ⇒ 不新增待写段").isEmpty();
		assertThat(component(withoutInFlight, "fullText")).isEqualTo("前缀");
		assertThat(component(withoutInFlight, "pendingSegment")).as("历史未承载前缀 ⇒ 待写段就是前缀")
			.isEqualTo("前缀");
	}

	// ── C25-a：快照 provider 精确绑定 ──────────────────────────────────────────

	/**
	 * providerId 非空才做"解析结果是否别家"的防御；null 不触发；同家复用，异家仍
	 * {@link ProviderGoneException}。
	 */
	@Test
	void runtimeForSnapshotKeepsNullGuardAndStillRejectsAnotherProvider() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-g3-provider");
		snapshot.setModelId("test-model");

		snapshot.setProviderId(null);
		when(this.providerRegistry.target(isNull(), eq("test-model")))
			.thenReturn(Optional.of(target(9L, "test-model")));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
			.thenReturn(this.runtime);
		assertThat(ReflectionTestUtils.<ProviderRuntime>invokeMethod(this.service, "runtimeForSnapshot",
				"run-g3-provider", snapshot)).as("providerId 为空 ⇒ 不做不匹配判定").isSameAs(this.runtime);

		snapshot.setProviderId(7L);
		when(this.providerRegistry.target(eq(7L), eq("test-model"))).thenReturn(Optional.of(target(7L, "test-model")));
		assertThat(ReflectionTestUtils.<ProviderRuntime>invokeMethod(this.service, "runtimeForSnapshot",
				"run-g3-provider", snapshot)).as("同家 ⇒ 复用").isSameAs(this.runtime);

		when(this.providerRegistry.target(eq(7L), eq("test-model"))).thenReturn(Optional.of(target(9L, "test-model")));
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.service, "runtimeForSnapshot",
				"run-g3-provider", snapshot)).as("异家 ⇒ 仍失败关闭").isInstanceOf(ProviderGoneException.class);
	}

	// ── C25-c：受保护 pending 的收集 ───────────────────────────────────────────

	/**
	 * current 为 null ⇒ 不并入；current 与本轮相同 ⇒ 不重复读取；current 为别的轮 ⇒ 正常并入。
	 */
	@Test
	void protectedToolCallIdsKeepsNullGuardAndDeduplicatesCurrentRun() {
		when(this.store.pendingsLenient("run-self")).thenReturn(List.of(pending("self-1", PendingToolCall.PENDING)));
		when(this.store.pendingsLenient("run-other")).thenReturn(List.of(pending("other-1", PendingToolCall.PENDING)));
		when(this.store.activeRunIds("s-g3")).thenReturn(Set.of());

		when(this.store.sessionCurrentRunId("s-g3")).thenReturn(null);
		Set<String> nullCurrent = this.invokeProtectedToolCallIds();
		assertThat(nullCurrent).containsExactly("self-1");
		verify(this.store, never()).pendingsLenient("run-other");

		clearInvocations(this.store);
		when(this.store.sessionCurrentRunId("s-g3")).thenReturn("run-self");
		assertThat(this.invokeProtectedToolCallIds()).containsExactly("self-1");
		verify(this.store, times(1)).pendingsLenient("run-self");

		clearInvocations(this.store);
		when(this.store.sessionCurrentRunId("s-g3")).thenReturn("run-other");
		assertThat(this.invokeProtectedToolCallIds()).containsExactlyInAnyOrder("self-1", "other-1");
		verify(this.store, times(1)).pendingsLenient("run-other");
	}

	// ── C25-e：失败文案的派生码判定 ────────────────────────────────────────────

	/**
	 * 中文 + 基础码走白名单原文；中文 + 派生码与英文均查 {@code error.<code>}；
	 * code 为 null 时按当前安全 fallback 查本地化文案。
	 */
	@Test
	void messageForUsesEqualsForDerivedCodeAndFallsBackOnNullCode() {
		ReflectionTestUtils.setField(this.service, "messageSource", this.messageSource);
		when(this.messageSource.getMessage(any(String.class),
				org.mockito.ArgumentMatchers.<Object[]>isNull(), any(Locale.class))).thenReturn("copy");

		LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
		assertThat(this.invokeMessageFor(ErrorCodes.AI_RUN_FAILED)).isEqualTo("回退文案");
		verifyNoInteractions(this.messageSource);

		String derived = ErrorCodes.TOOL_BUDGET_EXHAUSTED + "_AFTER_TOOL_SIDE_EFFECT";
		assertThat(this.invokeMessageFor(derived)).as("派生码不再吃中文白名单").isEqualTo("copy");
		verify(this.messageSource).getMessage("error." + derived, null, Locale.SIMPLIFIED_CHINESE);

		LocaleContextHolder.setLocale(Locale.ENGLISH);
		assertThat(this.invokeMessageFor(ErrorCodes.AI_RUN_FAILED)).isEqualTo("copy");
		verify(this.messageSource).getMessage("error." + ErrorCodes.AI_RUN_FAILED, null, Locale.ENGLISH);

		assertThat(this.invokeMessageFor(null)).as("当前空码安全回落到本地化文案，不再抛 NPE").isEqualTo("copy");
	}

	@Test
	void memoryConvergenceUsesStrictPendingsAndDoesNotReplaceFactsAfterReadFailure() {
		String runId = "run-strict-pending";
		String sessionId = "s-strict-pending";
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setTurnId("turn-strict-pending");
		snapshot.setClientRequestId("request-strict-pending");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(System.currentTimeMillis());
		snapshot.setStatus(RunSnapshot.DONE);
		when(this.store.isWritePermitted(runId, "memory convergence")).thenReturn(true);
		when(this.store.get(runId)).thenReturn(snapshot);
		when(this.store.pendings(runId)).thenThrow(new AiStateUnavailableException("pending read failed"));

		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.service, "convergeMemory", runId, sessionId,
				List.of(new UserMessage("不能写入降级事实")))).isInstanceOf(AiStateUnavailableException.class);

		verify(this.store).pendings(runId);
		verify(this.store, never()).pendingsLenient(runId);
		assertThat(TestChatServices.factsOf(this.service).turns(sessionId)).isEmpty();
	}

	@Test
	void resumeSnapshotBindsTheCurrentlyHeldLeaseEpoch() {
		String runId = "run-resume-epoch";
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setRunEpoch(1L);
		when(this.store.get(runId)).thenReturn(snapshot);
		when(this.store.heldRunEpoch(runId)).thenReturn(7L);

		RunSnapshot resumed = ReflectionTestUtils.invokeMethod(this.service, "resumeSnapshot", runId);

		assertThat(resumed).isNotNull();
		assertThat(resumed.getRunEpoch()).as("接管后终态提交必须使用当前租约 epoch，而非崩溃前旧值")
			.isEqualTo(7L);
	}

	@Test
	void terminalTurnPreservesTheExistingToolCallAndResultFacts() {
		String runId = "run-terminal-tool-facts";
		String sessionId = "s-terminal-tool-facts";
		TestChatServices.seedHistory(this.service, sessionId, List.of(
				new UserMessage("列出任务"),
				AssistantMessage.builder().toolCalls(List.of(
						new AssistantMessage.ToolCall("call-1", "function", "list_tasks", "{}"))).build(),
				org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(
						new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
								"call-1", "list_tasks", "[]"))).build()));
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setTurnId(TestChatServices.factsOf(this.service).turns(sessionId).getLast().turnId());
		snapshot.setRequestText("列出任务");
		snapshot.setClientRequestId("request-terminal-tool-facts");
		snapshot.setCreatedAtMs(System.currentTimeMillis());

		com.example.configmgr.ai.fact.TurnFact finalTurn = ReflectionTestUtils.invokeMethod(this.service,
				"kernelFinalTurn", snapshot, RunSnapshot.DONE);

		assertThat(finalTurn).isNotNull();
		assertThat(finalTurn.messages().stream().flatMap(message -> message.parts().stream())
				.map(com.example.configmgr.ai.fact.PartFact::kind))
			.contains("tool_call", "tool_result");
	}

	// ── 辅助 ─────────────────────────────────────────────────────────────────

	private String invokeMessageFor(String code) {
		return ReflectionTestUtils.invokeMethod(this.service, "messageFor", code, "回退文案");
	}

	private Set<String> invokeProtectedToolCallIds() {
		return ReflectionTestUtils.invokeMethod(this.service, "protectedToolCallIds", "run-self", "s-g3");
	}

	private static String component(Object value, String name) throws Exception {
		java.lang.reflect.Method accessor = value.getClass().getDeclaredMethod(name);
		accessor.setAccessible(true);
		return (String) accessor.invoke(value);
	}

	private static PendingToolCall pending(String id, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setStatus(status);
		return pending;
	}

	private static AiConfigService.ChatTarget target(Long providerId, String modelId) {
		AiConfigService.ResolvedProvider resolved = new AiConfigService.ResolvedProvider(providerId,
				"test-provider", "http://localhost", "/chat/completions", modelId, "key", "fp", false);
		return new AiConfigService.ChatTarget(resolved, modelId, false);
	}

}
