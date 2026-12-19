package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.MessageSource;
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

	private final ResilientChatService service = new ResilientChatService(this.providerRegistry,
			mock(ChatMemory.class), this.codec, this.store, mock(RunRegistry.class), mock(ToolRegistry.class),
			mock(ContextBuilder.class), mock(AiSessionService.class), this.properties,
			mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));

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
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any()))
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

	// ── C25-b：工具状态一致性 ──────────────────────────────────────────────────

	/**
	 * 两个不同 status ⇒ null（不再继续折算）；相同 status ⇒ 该 status；非字符串 state 仍 null。
	 */
	@Test
	void targetToolStatusRequiresEveryRequiredIdToAgree() throws Exception {
		TranscriptEntry same = entry("{\"entryId\":\"e1\",\"toolCallStates\":{\"a\":{\"status\":\"DONE\"},"
				+ "\"b\":{\"status\":\"DONE\"}}}");
		TranscriptEntry different = entry("{\"entryId\":\"e1\",\"toolCallStates\":{\"a\":{\"status\":\"DONE\"},"
				+ "\"b\":{\"status\":\"PENDING\"}}}");
		TranscriptEntry missingStatus = entry("{\"entryId\":\"e1\",\"toolCallStates\":{\"a\":{\"status\":1}}}");

		assertThat(this.<String>invokeTargetToolStatus(same, List.of("a", "b"))).isEqualTo("DONE");
		assertThat(this.<String>invokeTargetToolStatus(different, List.of("a", "b"))).isNull();
		assertThat(this.<String>invokeTargetToolStatus(missingStatus, List.of("a"))).isNull();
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
	 * code 为 null 仍在 {@code baseCode} 处失败（不因空安全相等变成正常返回）。
	 */
	@Test
	void messageForUsesEqualsForDerivedCodeAndStillFailsOnNullCode() {
		ReflectionTestUtils.setField(this.service, "messageSource", this.messageSource);
		when(this.messageSource.getMessage(any(String.class),
				org.mockito.ArgumentMatchers.<Object[]>isNull(), any(Locale.class))).thenReturn("copy");

		assertThat(this.invokeMessageFor(ErrorCodes.AI_RUN_FAILED))
			.as("无运行上下文时固定回落 ZH 白名单").isEqualTo("回退文案");
		verifyNoInteractions(this.messageSource);

		String derived = ErrorCodes.TOOL_BUDGET_EXHAUSTED + "_AFTER_TOOL_SIDE_EFFECT";
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(null, RequestContext.ZH)) {
			assertThat(this.invokeMessageFor(derived)).as("派生码不再吃中文白名单").isEqualTo("copy");
			verify(this.messageSource).getMessage("error." + derived, null, Locale.SIMPLIFIED_CHINESE);
		}

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(null, RequestContext.EN)) {
			assertThat(this.invokeMessageFor(ErrorCodes.AI_RUN_FAILED)).isEqualTo("copy");
			verify(this.messageSource).getMessage("error." + ErrorCodes.AI_RUN_FAILED, null, Locale.ENGLISH);
		}

		assertThatThrownBy(() -> this.invokeMessageFor(null)).isInstanceOf(NullPointerException.class);
	}

	// ── D2：空值安全相等 ────────────────────────────────────────────────────────

	@Test
	void historyToolResponseCheckDoesNotFailOnNullPendingToolCallId() {
		PendingToolCall pending = pending(null, PendingToolCall.PENDING);
		org.springframework.ai.chat.messages.ToolResponseMessage response = org.springframework.ai.chat.messages.ToolResponseMessage
			.builder()
			.responses(List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("call-1",
					"create_task", "{}")))
			.build();

		Boolean result = ReflectionTestUtils.invokeMethod(ResilientChatService.class,
				"isHistoryHasToolResponse", List.of(response), pending);

		assertThat(result).isFalse();
	}

	@Test
	void historyToolCallCheckDoesNotFailOnNullToolCallId() {
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "create_task", "{}")))
			.build();

		Boolean result = ReflectionTestUtils.invokeMethod(ResilientChatService.class, "isHistoryHasToolCall",
				List.of(assistant), (String) null);

		assertThat(result).isFalse();
	}

	@Test
	void recoveryErrorEntryCheckTreatsNullEntryIdsAsEqual() throws Exception {
		TranscriptEntry recoveredWithoutId = entry("{\"entryId\":null,\"kind\":\"assistant\"}");
		TranscriptEntry persistedWithoutId = entry(
				"{\"entryId\":null,\"kind\":\"assistant\",\"errorCode\":\"AI_RUN_FAILED\"}");
		TranscriptEntry persistedWithId = entry(
				"{\"entryId\":\"entry-persisted\",\"kind\":\"assistant\",\"errorCode\":\"AI_RUN_FAILED\"}");

		Boolean nullReceiver = ReflectionTestUtils.invokeMethod(ResilientChatService.class, "isRecoveryErrorEntry",
				List.of(recoveredWithoutId), persistedWithId);
		Boolean bothNull = ReflectionTestUtils.invokeMethod(ResilientChatService.class, "isRecoveryErrorEntry",
				List.of(recoveredWithoutId), persistedWithoutId);

		assertThat(nullReceiver).isFalse();
		assertThat(bothNull).isTrue();
	}

	// ── 辅助 ─────────────────────────────────────────────────────────────────

	private String invokeMessageFor(String code) {
		return ReflectionTestUtils.invokeMethod(this.service, "messageFor", code, "回退文案");
	}

	private Set<String> invokeProtectedToolCallIds() {
		return ReflectionTestUtils.invokeMethod(this.service, "protectedToolCallIds", "run-self", "s-g3");
	}

	private String invokeTargetToolStatus(TranscriptEntry entry, List<String> ids) {
		return ReflectionTestUtils.invokeMethod(ResilientChatService.class, "targetToolStatus", entry, ids);
	}

	private TranscriptEntry entry(String json) throws Exception {
		return com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(json, TranscriptEntry.class);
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
		return new AiConfigService.ChatTarget(resolved, modelId);
	}

}
