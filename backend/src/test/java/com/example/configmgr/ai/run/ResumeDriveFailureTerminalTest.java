package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>I6：续跑驱动阶段的身份失效必须落成终态</b>。
 *
 * <h2>缺陷</h2>
 * {@code ResilientChatService.runtimeForSnapshot} 在"快照 provider/model 此刻不可用"时抛错
 * （不跨 provider 续跑）；旧实现里 {@code ResumeService} 的驱动任务只 {@code out.error(...)} 了事 ——
 * 快照<b>仍是 RUNNING</b>、没有驱动方，会话门也被释放 ⇒ 这一轮变成"半死轮"：既不会被判终态，
 * 又没有人能推进。
 *
 * <h2>本批口径</h2>
 * 驱动任务捕获异常后：① 发既有 {@code AI_RESUME_FAILED} 错误帧（协议不变）；② 把快照落成
 * <b>FAILED</b> 终态（身份失效时错误码带 {@code PROVIDER_GONE} 前缀，机器可读）；③ 清空
 * in-flight（不再有"挂起中的工具"）；④ 会话门在 finally 释放。
 */
class ResumeDriveFailureTerminalTest {

	private static final String RUN_ID = "run-drive-failure";

	private static final String SESSION_ID = "s-drive-failure";

	private final RefusingDriveStore store = new RefusingDriveStore();

	/** run 级键/帧面按身份拼：种子快照与驱动失败终局都要处在显式身份作用域。 */
	private RequestContextUtils.SafeCloseable identity;

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
			this.toolCallingManager, this.executor, this.properties, this.cancellations,
			this.limiter);

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.chatService.systemPromptText(any(AiContext.class)))
			.thenReturn("SYSTEM");
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
		ReflectionTestUtils.setField(this.service, "sessionGate", this.sessionGate);
		seedSuspendedRun();
	}

	@Test
	void providerGoneAtDriveTimeLandsAsFailedTerminalState() {
		org.mockito.Mockito.doThrow(new ProviderGoneException(RUN_ID, 7L, "model-x"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).as("身份失效必须落 FAILED 终态，不能停在 RUNNING")
			.isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).as("机器可读的错误码前缀 + 本次选定记录语言文案")
			.isEqualTo("PROVIDER_GONE：" + ResumeService.PROVIDER_GONE_MESSAGE)
			.doesNotContain("ProviderGoneException");
		assertThat(snapshot.getInFlightToolCalls()).as("不再有挂起中的工具").isEmpty();
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.PROVIDER_GONE_MESSAGE));
		verify(this.chatService).failureHistory(any(RunSnapshot.class), any(), any(),
				eq(com.example.configmgr.common.ErrorCodes.AI_PROVIDER_GONE),
				eq(ResumeService.PROVIDER_GONE_MESSAGE));
		verify(this.sessionGate).isReleased(eq(SESSION_ID), eq(RUN_ID), anyString());
	}

	@Test
	void providerGoneAtDriveTimeUsesEnglishRecordLanguageForHistoryErrorAndEmitter() {
		seedSuspendedRun(com.example.configmgr.ai.tenant.RequestContext.EN);
		org.mockito.Mockito.doThrow(new ProviderGoneException(RUN_ID, 7L, "model-x"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		ResumeService.ResumeResult result;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new com.example.configmgr.ai.tenant.TenantUser(1L, 101L),
				com.example.configmgr.ai.tenant.RequestContext.ZH)) {
			result = this.service.resume(RUN_ID);
		}

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).as("EN 记录在 ZH 线程下仍使用英文 provider-gone 文案")
			.isEqualTo("PROVIDER_GONE：" + ResumeService.PROVIDER_GONE_MESSAGE_EN);
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.PROVIDER_GONE_MESSAGE_EN));
		verify(this.chatService).failureHistory(any(RunSnapshot.class), any(), any(),
				eq(com.example.configmgr.common.ErrorCodes.AI_PROVIDER_GONE),
				eq(ResumeService.PROVIDER_GONE_MESSAGE_EN));
	}

	@Test
	void genericDriveFailureAlsoLandsAsFailedTerminalState() {
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError())
			.isEqualTo(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED + "："
					+ ResumeService.AI_RESUME_FAILED_MESSAGE)
			.doesNotContain("IllegalStateException");
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.AI_RESUME_FAILED_MESSAGE));
		verify(this.sessionGate).isReleased(eq(SESSION_ID), eq(RUN_ID), anyString());
	}

	@Test
	void genericDriveFailureUsesEnglishRecordLanguageForErrorAndEmitter() {
		seedSuspendedRun(com.example.configmgr.ai.tenant.RequestContext.EN);
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new com.example.configmgr.ai.tenant.TenantUser(1L, 101L),
				com.example.configmgr.ai.tenant.RequestContext.ZH)) {
			this.service.resume(RUN_ID);
		}

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).as("EN 记录在 ZH 线程下仍使用英文 resume-failed 文案")
			.isEqualTo(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED + "："
					+ ResumeService.AI_RESUME_FAILED_MESSAGE_EN);
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.AI_RESUME_FAILED_MESSAGE_EN));
	}

	@Test
	void resumeSuspendedToolRoundWithInFlightUsesExplicitResumeIntentThenDriveFailureLandsFailed() {
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.setInFlightToolCalls(List.of(pending("call-resume-tool")));
		this.store.save(seeded);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(), any())).thenReturn("ok");
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
				any(java.util.List.class))).thenReturn(new org.springframework.ai.chat.prompt.Prompt(List.of()));
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).as("显式 resume 意图必须放行 SUSPENDED+inFlight → RUNNING，随后 drive failure 落 FAILED")
			.isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.AI_RESUME_FAILED_MESSAGE));
	}

	// ── Task 2: drive failure 拒写后按权威状态分流 ───────────────────────────

	@Test
	void driveFailureRefusalOnCancelledDoesNotEmitErrorOrUnconfirmed() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.CANCELLED);
			s.setCancelled(true);
			s.setError("AI_RUN_CANCELLED：本轮由用户取消");
		});
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		verify(this.emitter, never()).error(anyString(), anyString());
		verify(this.emitter, never()).unresolvedEnding(anyString(), anyString(), any());
	}

	@Test
	void driveFailureRefusalOnDoneReconcilesExistingTerminal() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.DONE);
			s.setCancelled(false);
			s.setFinalText("已有成功终局");
			s.setError(null);
		});
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		verify(this.emitter).reconcileTerminalFrame(anyString());
		verify(this.emitter, never()).error(anyString(), anyString());
		verify(this.emitter, never()).unresolvedEnding(anyString(), anyString(), any());
	}

	@Test
	void driveFailureRefusalOnFailedReconcilesExistingTerminal() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.FAILED);
			s.setCancelled(false);
			s.setError("REAL_FAILED：真实失败");
		});
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
		verify(this.emitter).reconcileTerminalFrame(anyString());
		verify(this.emitter, never()).error(anyString(), anyString());
		verify(this.emitter, never()).unresolvedEnding(anyString(), anyString(), any());
	}

	@Test
	void driveFailureRefusalOnSuspendedEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.SUSPENDED);
			s.setCancelled(false);
			s.setInFlightToolCalls(List.of(pending("call-drive-refusal")));
			s.setError(null);
		});
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).hasSize(1);
		verify(this.emitter).unresolvedEnding(eq(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE),
				anyString(), eq(java.util.Map.of("unconfirmed", true)));
		verify(this.emitter, never()).error(anyString(), anyString());
	}

	@Test
	void driveFailureRefusalOnRunningEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.RUNNING);
			s.setCancelled(false);
			s.setInFlightToolCalls(new java.util.ArrayList<>());
			s.setError(null);
		});
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);
		verify(this.emitter).unresolvedEnding(eq(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE),
				anyString(), eq(java.util.Map.of("unconfirmed", true)));
		verify(this.emitter, never()).error(anyString(), anyString());
	}

	@Test
	void driveFailureRefusalOnNullReadEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> this.store.failReadsAfterRefusal("NULL"));
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		verify(this.emitter).unresolvedEnding(eq(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE),
				anyString(), eq(java.util.Map.of("unconfirmed", true)));
		verify(this.emitter, never()).error(anyString(), anyString());
	}

	@Test
	void driveFailureRefusalOnThrowingReadEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> this.store.failReadsAfterRefusal("THROW"));
		org.mockito.Mockito.doThrow(new IllegalStateException("boom"))
			.when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class),
					org.mockito.ArgumentMatchers.<List<Message>>any(), eq(this.emitter));

		this.service.resume(RUN_ID);

		verify(this.emitter).unresolvedEnding(eq(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE),
				anyString(), eq(java.util.Map.of("unconfirmed", true)));
		verify(this.emitter, never()).error(anyString(), anyString());
	}

	private static PendingToolCall pending(String toolCallId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static final class RefusingDriveStore extends InMemoryRunStore {

		private volatile java.util.function.Consumer<RunSnapshot> terminalRefusal;

		private volatile String postRefusalRead;

		void refuseTerminalWith(java.util.function.Consumer<RunSnapshot> refusal) {
			this.terminalRefusal = refusal;
		}

		void failReadsAfterRefusal(String mode) {
			this.postRefusalRead = mode;
		}

		@Override
		public boolean isTerminalSavedUnlessCancelled(RunSnapshot snapshot) {
			java.util.function.Consumer<RunSnapshot> refusal = this.terminalRefusal;
			if (refusal != null) {
				this.terminalRefusal = null;
				refusal.accept(snapshot);
				return false;
			}
			return super.isTerminalSavedUnlessCancelled(snapshot);
		}

		@Override
		public RunSnapshot get(String runId) {
			if ("NULL".equals(this.postRefusalRead)) {
				return null;
			}
			if ("THROW".equals(this.postRefusalRead)) {
				throw new com.example.configmgr.common.AiStateUnavailableException("post-refusal read failed");
			}
			return super.get(runId);
		}

	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private void seedSuspendedRun() {
		seedSuspendedRun(com.example.configmgr.ai.tenant.RequestContext.ZH);
	}

	private void seedSuspendedRun(String language) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setProviderId(7L);
		snapshot.setModelId("model-x");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setLanguage(language);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("问题"))));
		this.store.save(snapshot);
	}

}
