package com.example.configmgr.ai.gate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.resultview.ListTasksResultViewProvider;
import com.example.configmgr.ai.resultview.ResultView;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * list_tasks resultView 恢复三路径中的续跑/重放两路径：
 * 成功结算后缺 tool_result 的 presence 幂等补偿，以及 OK ledger 重放带历史视图。
 */
class ListTasksResultViewRecoveryTest {

	private static final String RUN_ID = "run-list-resultview";

	private static final String SESSION_ID = "s-list-resultview";

	private static final String CALL_ID = "call-list-resultview-1";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final AiProperties properties = new AiProperties();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final TaskService taskService = mock(TaskService.class);

	private final ListTasksResultViewProvider provider = new ListTasksResultViewProvider(this.taskService,
			this.properties);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of());

	private SpToolCallingManager manager;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("list_tasks")).thenReturn(ToolMeta.RiskLevel.READ);
		this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate,
				this.toolRegistry, this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
				List.of());
		this.manager.setResultViewProviders(List.of(this.provider));
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void missingToolResultAfterSuccessfulSettlementIsCompensatedFromPersistedTextOnce() {
		String text = listTasksText();
		PendingToolCall pending = settled(ToolOutcome.OK, text);
		this.store.putPending(RUN_ID, pending);
		this.store.appendLedger(RUN_ID, pending, text);
		int ledgerSize = this.store.ledger(RUN_ID).size();

		String first = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(first).isEqualTo(text);
		List<Map<String, Object>> results = toolResults();
		assertThat(results).hasSize(1);
		Map<String, Object> frame = results.getFirst();
		assertThat(frame).containsEntry("outcome", ToolOutcome.OK.wire())
			.containsEntry("reused", true)
			.containsEntry("executed", true)
			.containsEntry("executedBy", "instance-prior");
		assertThat(resultViewOf(frame)).isNotNull();
		assertThat(resultViewOf(frame)).containsEntry("kind", "table")
			.containsEntry("id", "rv-" + CALL_ID);
		List<Map<String, Object>> rows = rowsOf(resultViewOf(frame));
		assertThat(rows).hasSize(2);
		assertThat(String.valueOf(rows.getFirst().get("id"))).isEqualTo("7");
		assertThat(rows.getFirst()).containsEntry("title", "历史标题").containsEntry("step", "EXPORT");
		assertThat(String.valueOf(rows.get(1).get("id"))).isEqualTo("8");
		verify(this.taskService, never()).findAll();
		assertThat(this.store.ledger(RUN_ID)).hasSize(ledgerSize);

		String second = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(second).isEqualTo(text);
		assertThat(toolResults()).as("已有 tool_result 的 PRESENT 路径不得重复补发").hasSize(1);
		assertThat(this.store.ledger(RUN_ID)).hasSize(ledgerSize);
		verify(this.taskService, never()).findAll();
	}

	@Test
	void presentToolResultSkipsResumeCompensationWithoutBuildingAView() {
		PendingToolCall pending = settled(ToolOutcome.OK, listTasksText());
		this.store.putPending(RUN_ID, pending);
		this.store.seedArchive(RUN_ID, Map.of("type", "tool_result", "toolCallId", CALL_ID, "seq", 1L));
		int before = this.store.events(RUN_ID).size();

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(listTasksText());
		assertThat(this.store.events(RUN_ID)).as("PRESENT 不重发").hasSize(before);
		verify(this.taskService, never()).findAll();
	}

	@Test
	void unknownArchivePresenceConservativelyDoesNotResendOrFabricateView() {
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.toolResultPresence(any(PendingToolCall.class)))
			.thenReturn(SseChatEmitter.ToolResultPresence.UNKNOWN);
		RunRegistry unavailableRegistry = mock(RunRegistry.class);
		when(unavailableRegistry.of(RUN_ID)).thenReturn(emitter);
		SpToolCallingManager conservativelyUnavailable = SpToolCallingManagerTestFactory.create(this.store,
				unavailableRegistry, mock(ConfirmGate.class), this.toolRegistry, this.codec, this.beacon,
				this.cancellations, new ToolResultLimiter(this.properties), List.of());
		conservativelyUnavailable.setResultViewProviders(List.of(this.provider));
		PendingToolCall pending = settled(ToolOutcome.OK, listTasksText());
		this.store.putPending(RUN_ID, pending);

		String text = conservativelyUnavailable.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(listTasksText());
		verify(emitter, never()).toolResult(any(PendingToolCall.class), anyBoolean(), anyString());
		verify(emitter, never()).toolResult(any(PendingToolCall.class), anyBoolean(), anyString(), any());
		verify(this.taskService, never()).findAll();
		assertThat(toolResults()).isEmpty();
	}

	@Test
	void okLedgerReplayEmitsHistoricalResultViewWithoutExecutingOrWritingLedger() {
		String text = listTasksText();
		PendingToolCall seeded = settled(ToolOutcome.OK, text);
		this.store.appendLedger(RUN_ID, seeded, text);
		PendingToolCall request = requestPending();
		this.store.putPending(RUN_ID, request);
		int ledgerSize = this.store.ledger(RUN_ID).size();

		String replayed = this.manager.resolvePending(RUN_ID, prompt(), request);

		assertThat(replayed).isEqualTo(text);
		List<Map<String, Object>> results = toolResults();
		assertThat(results).hasSize(1);
		Map<String, Object> frame = results.getFirst();
		assertThat(frame).containsEntry("outcome", ToolOutcome.OK.wire())
			.containsEntry("reused", true)
			.containsEntry("executed", true)
			.containsEntry("executedBy", "instance-prior");
		assertThat(resultViewOf(frame)).isNotNull();
		assertThat(resultViewOf(frame)).containsEntry("kind", "table")
			.containsEntry("id", "rv-" + CALL_ID);
		assertThat(String.valueOf(rowsOf(resultViewOf(frame)).getFirst().get("id"))).isEqualTo("7");
		verify(this.taskService, never()).findAll();
		assertThat(this.store.ledger(RUN_ID)).hasSize(ledgerSize);
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isNull();
	}

	@ParameterizedTest
	@EnumSource(value = ToolOutcome.class, names = { "FAILED", "CANCELLED" })
	void nonOkLedgerReplayDoesNotProduceResultView(ToolOutcome outcome) {
		String text = listTasksText();
		PendingToolCall seeded = settled(outcome, text);
		this.store.appendLedger(RUN_ID, seeded, text);
		PendingToolCall request = requestPending();
		this.store.putPending(RUN_ID, request);

		String replayed = this.manager.resolvePending(RUN_ID, prompt(), request);

		assertThat(replayed).isEqualTo(text);
		List<Map<String, Object>> results = toolResults();
		assertThat(results).hasSize(1);
		assertThat(results.getFirst().containsKey("resultView"))
			.as("失败/取消不得产 resultView").isFalse();
		verify(this.taskService, never()).findAll();
	}

	@Test
	void unparseableOkLedgerResultFallsBackToRawResultWithoutView() {
		String text = "- #7 [IMPORT] 旧形态只有三列";
		PendingToolCall seeded = settled(ToolOutcome.OK, text);
		this.store.appendLedger(RUN_ID, seeded, text);
		PendingToolCall request = requestPending();
		this.store.putPending(RUN_ID, request);

		String replayed = this.manager.resolvePending(RUN_ID, prompt(), request);

		assertThat(replayed).isEqualTo(text);
		List<Map<String, Object>> results = toolResults();
		assertThat(results).hasSize(1);
		assertThat(results.getFirst().containsKey("resultView")).isFalse();
		assertThat(String.valueOf(results.getFirst().get("result"))).isEqualTo(text);
		verify(this.taskService, never()).findAll();
	}

	@Test
	void unparseableMissingFrameCompensationStillRestoresOriginalResultWithoutView() {
		String text = "- #7 [IMPORT] 旧形态只有三列";
		PendingToolCall pending = settled(ToolOutcome.OK, text);
		this.store.putPending(RUN_ID, pending);

		String result = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(result).isEqualTo(text);
		List<Map<String, Object>> results = toolResults();
		assertThat(results).hasSize(1);
		assertThat(results.getFirst().containsKey("resultView")).isFalse();
		assertThat(String.valueOf(results.getFirst().get("result"))).isEqualTo(text);
		verify(this.taskService, never()).findAll();
	}

	@Test
	void ledgerReplayWithoutResultViewUsesLegacyThreeArgToolResult() {
		String text = listTasksText();
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		SpToolCallingManager legacy = managerWithEmitter(emitter, List.of());
		PendingToolCall seeded = settled(ToolOutcome.OK, text);
		this.store.appendLedger(RUN_ID, seeded, text);
		PendingToolCall request = requestPending();
		this.store.putPending(RUN_ID, request);
		int ledgerSize = this.store.ledger(RUN_ID).size();

		String replayed = legacy.resolvePending(RUN_ID, prompt(), request);

		assertThat(replayed).isEqualTo(text);
		verify(emitter).toolResult(any(PendingToolCall.class), eq(true), eq(text));
		verify(emitter, never()).isToolResultArchived(any(PendingToolCall.class), anyBoolean(), anyString(), any(),
				any());
		assertThat(this.store.ledger(RUN_ID)).hasSize(ledgerSize);
		verify(this.taskService, never()).findAll();
	}

	@Test
	void resumeCompensationWithoutViewUsesLegacyThreeArgToolResultAndDoesNotClaimSuccess() {
		String text = listTasksText();
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.toolResultPresence(any(PendingToolCall.class)))
			.thenReturn(SseChatEmitter.ToolResultPresence.MISSING);
		SpToolCallingManager tolerant = managerWithEmitter(emitter, List.of(nullViewSupportingProvider()));
		PendingToolCall pending = settled(ToolOutcome.OK, text);
		this.store.putPending(RUN_ID, pending);
		Logger logger = (Logger) LoggerFactory.getLogger(SpToolCallingManager.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			String result = tolerant.resolvePending(RUN_ID, prompt(), pending);

			assertThat(result).isEqualTo(text);
			verify(emitter).toolResult(any(PendingToolCall.class), eq(true), eq(text));
			verify(emitter, never()).isToolResultArchived(any(PendingToolCall.class), anyBoolean(), anyString(), any(),
					any());
			assertThat(appender.list)
				.as("无视图路径无法确认归档时不得 INFO 宣称已补发")
				.noneMatch(event -> event.getLevel() == Level.INFO
						&& event.getFormattedMessage().contains("resume re-sent missing tool_result"));
			assertThat(appender.list)
				.anyMatch(event -> event.getLevel() == Level.WARN
						&& event.getFormattedMessage().contains("tool_result"));
			verify(this.taskService, never()).findAll();
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	@Test
	void resumeCompensationArchiveReadFailureDoesNotBlockSettlement() {
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.toolResultPresence(any(PendingToolCall.class)))
			.thenThrow(new IllegalStateException("archive down"));
		SpToolCallingManager tolerant = managerWithEmitter(emitter);
		PendingToolCall pending = settled(ToolOutcome.OK, listTasksText());
		this.store.putPending(RUN_ID, pending);

		String result = tolerant.resolvePending(RUN_ID, prompt(), pending);

		assertThat(result).isEqualTo(listTasksText());
		verify(this.taskService, never()).findAll();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
	}

	@Test
	void resumeCompensationUnconfirmedArchiveIsWarnedNotReportedAsResent() {
		String text = listTasksText();
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.toolResultPresence(any(PendingToolCall.class)))
			.thenReturn(SseChatEmitter.ToolResultPresence.MISSING);
		when(emitter.isToolResultArchived(any(PendingToolCall.class), anyBoolean(), anyString(), any(), any()))
			.thenReturn(false);
		SpToolCallingManager tolerant = managerWithEmitter(emitter);
		PendingToolCall pending = settled(ToolOutcome.OK, text);
		this.store.putPending(RUN_ID, pending);
		Logger logger = (Logger) LoggerFactory.getLogger(SpToolCallingManager.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			String result = tolerant.resolvePending(RUN_ID, prompt(), pending);

			assertThat(result).isEqualTo(text);
			verify(emitter).isToolResultArchived(any(PendingToolCall.class), eq(true), eq(text), any(), isNull());
			assertThat(appender.list)
				.as("归档未确认时不得 INFO 宣称已补发")
				.noneMatch(event -> event.getLevel() == Level.INFO
						&& event.getFormattedMessage().contains("resume re-sent missing tool_result"));
			assertThat(appender.list)
				.anyMatch(event -> event.getLevel() == Level.WARN
						&& event.getFormattedMessage().contains("tool_result"));
			verify(this.taskService, never()).findAll();
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	@Test
	void resumeCompensationCanSupportFailureFallsBackToTextFrameWithoutView() {
		String text = listTasksText();
		this.manager.setResultViewProviders(List.of(throwingCanSupportProvider()));
		PendingToolCall pending = settled(ToolOutcome.OK, text);
		this.store.putPending(RUN_ID, pending);
		Logger logger = (Logger) LoggerFactory.getLogger(SpToolCallingManager.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			String result = this.manager.resolvePending(RUN_ID, prompt(), pending);

			assertThat(result).isEqualTo(text);
			List<Map<String, Object>> results = toolResults();
			assertThat(results).hasSize(1);
			assertThat(results.getFirst().containsKey("resultView")).isFalse();
			assertThat(String.valueOf(results.getFirst().get("result"))).isEqualTo(text);
			assertThat(appender.list)
				.anyMatch(event -> event.getLevel() == Level.WARN
						&& event.getFormattedMessage().contains("canSupport"));
			verify(this.taskService, never()).findAll();
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	@Test
	void okLedgerReplayCanSupportFailureFallsBackToRawFrame() {
		String text = listTasksText();
		this.manager.setResultViewProviders(List.of(throwingCanSupportProvider()));
		PendingToolCall seeded = settled(ToolOutcome.OK, text);
		this.store.appendLedger(RUN_ID, seeded, text);
		PendingToolCall request = requestPending();
		this.store.putPending(RUN_ID, request);
		int ledgerSize = this.store.ledger(RUN_ID).size();
		Logger logger = (Logger) LoggerFactory.getLogger(SpToolCallingManager.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			String replayed = this.manager.resolvePending(RUN_ID, prompt(), request);

			assertThat(replayed).isEqualTo(text);
			List<Map<String, Object>> results = toolResults();
			assertThat(results).hasSize(1);
			assertThat(results.getFirst().containsKey("resultView")).isFalse();
			assertThat(String.valueOf(results.getFirst().get("result"))).isEqualTo(text);
			assertThat(appender.list)
				.anyMatch(event -> event.getLevel() == Level.WARN
						&& event.getFormattedMessage().contains("canSupport"));
			verify(this.taskService, never()).findAll();
			assertThat(this.store.ledger(RUN_ID)).hasSize(ledgerSize);
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private SpToolCallingManager managerWithEmitter(SseChatEmitter emitter) {
		return managerWithEmitter(emitter, List.of(this.provider));
	}

	private SpToolCallingManager managerWithEmitter(SseChatEmitter emitter,
			List<ToolResultViewProvider> providers) {
		RunRegistry mockRegistry = mock(RunRegistry.class);
		when(mockRegistry.of(RUN_ID)).thenReturn(emitter);
		SpToolCallingManager tolerant = SpToolCallingManagerTestFactory.create(this.store, mockRegistry,
				mock(ConfirmGate.class), this.toolRegistry, this.codec, this.beacon, this.cancellations,
				new ToolResultLimiter(this.properties), List.of());
		tolerant.setResultViewProviders(providers);
		return tolerant;
	}

	private static ToolResultViewProvider nullViewSupportingProvider() {
		return new ToolResultViewProvider() {
			@Override
			public boolean canSupport(String toolName) {
				return "list_tasks".equals(toolName);
			}

			@Override
			public ResultView build(String toolCallId, String toolName, String resultText) {
				return null;
			}
		};
	}

	private static ToolResultViewProvider throwingCanSupportProvider() {
		return new ToolResultViewProvider() {
			@Override
			public boolean canSupport(String toolName) {
				throw new IllegalStateException("canSupport broken");
			}

			@Override
			public ResultView build(String toolCallId, String toolName, String resultText) {
				return null;
			}
		};
	}

	private static String listTasksText() {
		return "（共 2 条，本次返回 2 条）\n- #7 [EXPORT] 历史标题 步骤:EXPORT 状态:ACTIVE\n"
				+ "- #8 [IMPORT] 另一条 步骤:PRECHECK 状态:ACTIVE";
	}

	private static PendingToolCall settled(ToolOutcome outcome, String text) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setExecuted(true);
		pending.setOutcome(outcome.wire());
		pending.setExecutedBy("instance-prior");
		pending.setResultText(text);
		return pending;
	}

	private static PendingToolCall requestPending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setArguments("{}");
		return pending;
	}

	private static Prompt prompt() {
		return new Prompt(List.of(new UserMessage("列出任务")));
	}

	private List<Map<String, Object>> toolResults() {
		return FrameWire.normalize(this.store.events(RUN_ID)).stream()
			.filter(frame -> "tool_result".equals(String.valueOf(frame.get("type"))))
			.filter(frame -> CALL_ID.equals(String.valueOf(frame.get("toolCallId"))))
			.toList();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> resultViewOf(Map<String, Object> frame) {
		return (Map<String, Object>) frame.get("resultView");
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> rowsOf(Map<String, Object> resultView) {
		Map<String, Object> data = (Map<String, Object>) resultView.get("data");
		Map<String, Object> inline = (Map<String, Object>) data.get("inline");
		return (List<Map<String, Object>>) inline.get("rows");
	}

}
