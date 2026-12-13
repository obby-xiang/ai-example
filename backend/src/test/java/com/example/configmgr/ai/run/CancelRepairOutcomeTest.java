package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消 repair 的受控 AppendOutcome 门控：只有 APPENDED / 两类幂等允许 settle→收敛记忆→relay→清场；
 * CONFLICT / AFTER / SKIPPED / 异常一律不记忆、不清场、不 relay、不 FINALIZED，且 outbox 原样保留。
 */
class CancelRepairOutcomeTest {

	private static final String SESSION_ID = "s-repair-outcome";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "repair-outcome");

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final CopyStore store = new CopyStore(this.mapper);

	private final InMemoryFrameStore frames = new InMemoryFrameStore();

	private final RunRegistry registry = new RunRegistry(this.store, null, this.frames, null, null, null);

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "ci-stub", "http://localhost",
			"/chat/completions", "k", null, null, this.chatModel, mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final ConfirmGate parkSettlement = mock(ConfirmGate.class);

	private final TerminalOutboxRelay relay = mock(TerminalOutboxRelay.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final List<List<Message>> memoryWrites = new CopyOnWriteArrayList<>();

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	private ResumeService resumeService;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		stubProvider();
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "repair-outcome-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		when(this.cancellations.cancelState(anyString()))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		doAnswer(invocation -> {
			this.memoryWrites.add(List.copyOf((List<Message>) invocation.getArgument(1)));
			return null;
		}).when(this.chatMemory).add(anyString(), anyList());
		when(this.sessionGate.acquire(anyString(), anyString(), anyString())).thenReturn(null);
		when(this.sessionGate.release(anyString(), anyString(), anyString())).thenReturn(true);
		when(this.relay.relay(any(TerminalOutbox.class), eq(false)))
			.thenReturn(new TerminalOutboxRelay.Result(true, true, 1, 1, null));
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		this.service.setParkSettlement(this.parkSettlement);
		ReflectionTestUtils.setField(this.service, "terminalRelay", this.relay);
		this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.service,
				mock(SpToolCallingManager.class), mock(ThreadPoolTaskExecutor.class), this.properties,
				this.cancellations, new ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(this.resumeService, "sessionGate", this.sessionGate);
		seedCancelledRun();
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
		this.watchdogExecutor.shutdownNow();
	}

	@Test
	void appendedArchivesOneCancelledDoneAndConverges() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));

		drive();

		assertThat(doneFrames()).as("归档 done 恰一条且为取消态").hasSize(1)
			.allSatisfy(frame -> assertThat(frame).containsEntry("cancelled", true));
		assertThat(this.service.cancelDoneArchived(RUN_ID)).isTrue();
		assertPositiveEffects();
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		assertThat(this.resumeService.cancelConfirmed(RUN_ID)).isEqualTo(ResumeService.CancelFinalize.ALREADY_TERMINAL);
	}

	@Test
	void terminalIdempotentIsTreatedAsSuccess() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.forceTerminalResult(new FrameStore.AppendResult(0L, null,
				FrameStore.AppendOutcome.TERMINAL_IDEMPOTENT, false, 0L, false));

		drive();

		assertThat(doneFrames()).as("幂等正例仍只有一条取消 done").hasSize(1)
			.allSatisfy(frame -> assertThat(frame).containsEntry("cancelled", true));
		assertThat(this.service.cancelDoneArchived(RUN_ID)).isTrue();
		assertPositiveEffects();
	}

	@Test
	void tokenIdempotentIsTreatedAsSuccess() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.forceTerminalResult(new FrameStore.AppendResult(0L, null,
				FrameStore.AppendOutcome.IDEMPOTENT, false, 0L, false));

		drive();

		assertThat(doneFrames()).as("幂等正例仍只有一条取消 done").hasSize(1)
			.allSatisfy(frame -> assertThat(frame).containsEntry("cancelled", true));
		assertThat(this.service.cancelDoneArchived(RUN_ID)).isTrue();
		assertPositiveEffects();
	}

	@Test
	void terminalConflictDoesNotConvergeOrFinalize() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.forceTerminalResult(new FrameStore.AppendResult(0L, null,
				FrameStore.AppendOutcome.TERMINAL_CONFLICT, false, 0L, false));

		drive();

		assertNegative("CONFLICT");
	}

	@Test
	void terminalAfterDoesNotConvergeOrFinalize() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.forceTerminalResult(new FrameStore.AppendResult(0L, null,
				FrameStore.AppendOutcome.TERMINAL_AFTER, false, 0L, false));

		drive();

		assertNegative("AFTER");
	}

	@Test
	void skippedDoesNotConvergeOrFinalize() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.forceTerminalResult(new FrameStore.AppendResult(0L, null,
				FrameStore.AppendOutcome.SKIPPED, false, 0L, false));

		drive();

		assertNegative("SKIPPED");
	}

	@Test
	void terminalAppendExceptionDoesNotConvergeOrFinalize() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("成功正文"), terminal("stop")));
		this.frames.failTerminalAppend(new IllegalStateException("terminal append exploded"));

		assertThatThrownBy(this::drive).isInstanceOf(IllegalStateException.class);

		assertNegative("EXCEPTION");
	}

	private void assertPositiveEffects() {
		assertThat(com.example.configmgr.ai.run.TestChatServices.factsOf(this.service).appendedTurns())
			.as("成功结局必须收敛 B1 事实").isNotEmpty();
		verify(this.parkSettlement, times(1)).settleCancelledToolCalls(eq(RUN_ID), anyList());
		verify(this.parkSettlement, times(1)).clearRunState(RUN_ID);
		verify(this.beacon, times(1)).clearRun(RUN_ID);
		verify(this.relay, times(1)).relay(any(TerminalOutbox.class), eq(false));
	}

	private void assertNegative(String label) {
		assertThat(doneFrames()).as(label + "：不得新增取消 done").isEmpty();
		RunSnapshot after = this.store.get(RUN_ID);
		assertThat(after.getStatus()).as(label + "：不得改写 run 终态").isEqualTo(RunSnapshot.CANCELLED);
		assertThat(after.isCancelled()).isTrue();
		assertThat(after.getAssistantContent()).as(label + "：不得改写 run 权威正文").isEqualTo("权威正文");
		assertThat(com.example.configmgr.ai.run.TestChatServices.factsOf(this.service).turns(SESSION_ID)
			.stream().flatMap(turn -> turn.messages().stream())
			.flatMap(message -> message.parts().stream())
			.noneMatch(part -> part.payload() != null && part.payload().contains("成功正文")))
			.as(label + "：不得把成功正文写进 B1 历史").isTrue();
		assertThat(this.service.cancelDoneArchived(RUN_ID)).as(label + "：不得声称取消终帧已归档").isFalse();
		String payloadBefore = this.store.readTerminalOutbox(RUN_ID).payload().toJson();
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		assertThat(this.resumeService.cancelConfirmed(RUN_ID))
			.as(label + "：不得返回 FINALIZED").isEqualTo(ResumeService.CancelFinalize.PERSIST_DENIED);
		assertThat(this.store.readTerminalOutbox(RUN_ID).payload().toJson())
			.as(label + "：outbox 原 payload 必须保留供重入").isEqualTo(payloadBefore);
		assertThat(this.memoryWrites).as(label + "：不得收敛记忆").isEmpty();
		verify(this.parkSettlement, never()).settleCancelledToolCalls(anyString(), anyList());
		verify(this.parkSettlement, never()).clearRunState(anyString());
		verify(this.beacon, never()).clearRun(RUN_ID);
		verify(this.relay, never()).relay(any(TerminalOutbox.class), eq(false));
	}

	private void drive() {
		SseChatEmitter out = this.registry.of(RUN_ID);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("按原语执行一次。")), out);
	}

	private List<Map<String, Object>> doneFrames() {
		return this.frames.readFrom(RUN_ID, 0L, 0).stream()
			.filter(frame -> "done".equals(String.valueOf(frame.get("type")))).toList();
	}

	private void seedCancelledRun() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		long now = System.currentTimeMillis();
		snapshot.setModelId(this.runtime.modelId());
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setStatus(RunSnapshot.CANCELLED);
		snapshot.setCancelled(true);
		snapshot.setAssistantContent("权威正文");
		com.example.configmgr.ai.run.TestChatServices.seedHistory(this.service, SESSION_ID,
				List.of(new SystemMessage("系统提示"), new UserMessage("按原语执行一次。")));
		this.store.save(snapshot);
	}

	private void stubProvider() {
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		when(this.providerRegistry.target(org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.eq(this.runtime.modelId())))
			.thenReturn(java.util.Optional.of(new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
					new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(null,
							this.runtime.providerCode(), this.runtime.baseUrl(), this.runtime.completionsPath(),
							this.runtime.modelId(), "", "fp", false),
					this.runtime.modelId(), false)));
		when(this.providerRegistry.forFrozenRequest(any(), eq(this.runtime.modelId()), any(), any(),
				org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(this.runtime);
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(
				org.springframework.ai.chat.messages.AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(
				org.springframework.ai.chat.messages.AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

	/** 生产口径的快照读：每次返回新反序列化对象，避免 persist 的内存改写穿透到断言。 */
	private static final class CopyStore extends InMemoryRunStore {

		private final ObjectMapper mapper;

		private CopyStore(ObjectMapper mapper) {
			this.mapper = mapper;
		}

		@Override
		public RunSnapshot get(String runId) {
			RunSnapshot stored = super.get(runId);
			if (stored == null) {
				return null;
			}
			try {
				return this.mapper.readValue(this.mapper.writeValueAsString(stored), RunSnapshot.class);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		}
	}

}
