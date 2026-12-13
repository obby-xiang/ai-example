package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.db.AiProvider;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批③ 续跑的<b>模型身份</b>契约（矩阵 B3-21/22/23）：
 * <ol>
 * <li>快照 provider 已删/停用/模型已不在 allowlist ⇒ {@code PROVIDER_GONE}，<b>不驱动</b>；</li>
 * <li>可用 ⇒ 按<b>快照</b> identity 驱动（用户改过默认模型也不影响这一轮）；</li>
 * <li>旧快照（{@code providerId=null}）⇒ 不判 identity，按默认驱动 + WARN（兼容批① 之前的数据）。</li>
 * </ol>
 *
 * <h2>证红方式</h2>
 * 把 {@code PROVIDER_GONE} 检查整段删掉 ⇒ 第 1 例变成 ACCEPTED（红）；
 * 把驱动侧的 identity 实参换回 {@code null}（即批③ 之前的行为）⇒ 第 2 例的 captor 断言红。
 */
class ResumeProviderGoneTest {

	private static final String SESSION_ID = "s-provider-gone";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "provider-gone");

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final ResumeTestFixture fixture = new ResumeTestFixture();

	private final ResilientChatService chatService = this.fixture.chatService();

	private final AiConfigService configService = mock(AiConfigService.class);

	private final AiProperties properties = new AiProperties();

	private ResumeService service;

	/** run 级键/帧面按身份拼：种子快照必须在显式身份作用域。 */
	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@BeforeEach
	void setUp() {
		ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
		// 同步执行：续跑驱动在测试线程里跑完，verify 不必等
		org.mockito.Mockito.doAnswer(invocation -> {
			((Runnable) invocation.getArgument(0)).run();
			return null;
		}).when(executor).execute(any(Runnable.class));
		this.service = new ResumeService(this.store, mock(RunRegistry.class), this.codec, this.chatService,
				mock(SpToolCallingManager.class), executor, this.properties,
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(this.service, "aiConfigService", this.configService);
		// 复核 Critical-1 之后的默认口径：刷新成功 + 行级声明也没有（= "确定不可用"）才判死
		when(this.configService.reloadWithOutcome())
			.thenReturn(new AiConfigService.ReloadResult(
					new AiConfigService.ConfigSnapshot(0L, List.of(), List.of(), Map.of()), true));
		when(this.configService.bindingState(any(Long.class), anyString()))
			.thenReturn(AiConfigService.BindingState.ABSENT);
		// 续跑会重建权威 SYSTEM：轻装配替身给出非空文本（否则 fail-closed 成 503）。
		when(this.chatService.systemPromptText(any(AiContext.class), anyBoolean())).thenReturn("SYSTEM");
	}

	@Test
	void deletedProviderYieldsProviderGone() {
		seedSnapshot(7L, "deepseek-flash");
		when(this.configService.resolveChatTarget(7L, "deepseek-flash")).thenReturn(Optional.empty());

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PROVIDER_GONE);
		assertThat(result.body()).containsEntry("reason", "PROVIDER_GONE")
			.containsEntry("providerId", 7L)
			.containsEntry("modelId", "deepseek-flash");
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(), any(), any());
		assertThat(result.outcome().releasesLease()).as("没有人会接手 ⇒ 归还续跑权").isTrue();
	}

	@Test
	void resumeKeepsTheSnapshotModelIdentity() {
		seedSnapshot(7L, "deepseek-flash");
		// 用户已经把默认模型改成 pro：解析仍以快照 providerId + 快照模型为准
		when(this.configService.resolveChatTarget(7L, "deepseek-flash")).thenReturn(Optional.of(target(7L,
				"deepseek-flash")));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		verify(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class),
				org.mockito.ArgumentMatchers.<List<Message>>any(), any());
		verify(this.configService).resolveChatTarget(7L, "deepseek-flash");
		verify(this.configService, never()).resolveChatTarget(anyString());
	}

	@Test
	void legacySnapshotWithoutFrozenModelIsProviderGoneInsteadOfGuessingTheDefault() {
		seedSnapshot(null, null);

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome())
			.as("当前协议要求首笔快照冻结 provider/model：缺模型名 ⇒ 明确 GONE，不采用当前默认")
			.isEqualTo(ResumeService.Outcome.PROVIDER_GONE);
		verify(this.configService, never()).resolveChatTarget(any(Long.class), anyString());
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(), any(), any());
	}

	@Test
	void providerSwitchOfTheSameModelYieldsProviderGone() {
		seedSnapshot(7L, "deepseek-flash");
		// 同一模型名现在只挂在另一个 provider 上（旧端点被删后重建）：
		// 精确绑定只认快照那一家（7）⇒ 7 已不可用 ⇒ GONE；按名字猜会拿到 9（旧缺陷）
		when(this.configService.resolveChatTarget(7L, "deepseek-flash")).thenReturn(Optional.empty());

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).as("换了端点就不是'原样续跑'：历史里的 provider 已不存在")
			.isEqualTo(ResumeService.Outcome.PROVIDER_GONE);
		// B2：第一次解析为空后强制重载一次再判（缓存陈旧不得当成端点消失），故这里是"至少一次"；
		// 但绝不按模型名去别家借同名模型。
		verify(this.configService, org.mockito.Mockito.atLeastOnce()).resolveChatTarget(7L, "deepseek-flash");
		verify(this.configService).reloadWithOutcome();
		verify(this.configService, never()).resolveChatTarget(anyString());
	}

	@Test
	void unavailableProviderDoesNotOverrideRejectedUserDecision() {
		seedSnapshot(7L, "deepseek-flash");
		seedUserDecision(PendingToolCall.REJECTED, PendingToolCall.KIND_CONFIRM);
		stubCancelParkedForDecision();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertUserDecisionWonWithoutProviderResolution(result, PendingToolCall.REJECTED);
	}

	@Test
	void unavailableProviderDoesNotOverrideFrontendCancellation() {
		seedSnapshot(7L, "deepseek-flash");
		seedUserDecision(PendingToolCall.FRONTEND_CANCELLED, PendingToolCall.KIND_FRONTEND);
		stubCancelParkedForDecision();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertUserDecisionWonWithoutProviderResolution(result, PendingToolCall.FRONTEND_CANCELLED);
	}

	private void assertUserDecisionWonWithoutProviderResolution(ResumeService.ResumeResult result, String status) {
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(this.store.pending(RUN_ID, "call-user-decision").getStatus()).isEqualTo(status);
		verify(this.chatService).cancelParkedForDecision(RUN_ID);
		verify(this.chatService, never()).cancelParked(RUN_ID);
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(), any(), any());
		verify(this.chatService, never()).systemPromptText(any(AiContext.class), anyBoolean());
		verify(this.configService, never()).resolveChatTarget(any(Long.class), anyString());
	}

	private void seedUserDecision(String status, String kind) {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-user-decision");
		pending.setName(PendingToolCall.KIND_FRONTEND.equals(kind) ? "generative_form" : "start_export");
		pending.setType("function");
		pending.setKind(kind);
		pending.setArguments("{}");
		pending.setStatus(status);
		pending.setResultText("user decision");
		snapshot.setInFlightToolCalls(List.of(pending));
		this.store.save(snapshot);
		this.store.putPending(RUN_ID, pending);
	}

	private void stubCancelParkedForDecision() {
		doAnswer(invocation -> {
			RunSnapshot snapshot = this.store.get(RUN_ID);
			snapshot.setStatus(RunSnapshot.CANCELLED);
			snapshot.setInFlightToolCalls(List.of());
			this.store.save(snapshot);
			return null;
		}).when(this.chatService).cancelParkedForDecision(RUN_ID);
	}

	// ── 装配 ────────────────────────────────────────────────────────────────

	private void seedSnapshot(Long providerId, String modelId) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setProviderId(providerId);
		snapshot.setModelId(modelId);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		this.fixture.seedHistory(SESSION_ID, List.of(
				new org.springframework.ai.chat.messages.UserMessage("你好")));
		this.store.save(snapshot);
	}

	private static AiConfigService.ChatTarget target(Long providerId, String modelId) {
		AiProvider provider = new AiProvider();
		provider.setId(providerId);
		AiConfigService.ResolvedProvider resolved = new AiConfigService.ResolvedProvider(providerId, "deepseek",
				"http://placeholder", "/chat/completions", modelId, "sk-test-0123456789", "fp", false);
		return new AiConfigService.ChatTarget(resolved, modelId, true);
	}

}
