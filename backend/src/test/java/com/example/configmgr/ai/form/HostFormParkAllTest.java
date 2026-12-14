package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link HostForm#parkAll} 的<b>多条目挂起</b>单点：同一批表单必须
 * 外置成一张完整的挂起面；挂起写失败必须把条目收敛成终态，绝不能留下
 * "看不见的 PENDING"挡住后续续跑。
 */
class HostFormParkAllTest {

	private static final String SESSION_ID = "s-host-park-all";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "host-park-all");

	private static final String CALL_1 = "call-draft-1";

	private static final String CALL_2 = "call-draft-2";

	private RequestContextUtils.SafeCloseable identity;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final AiProperties properties = new AiProperties();

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private TestHostForm form;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.properties.getPark().setEnabled(true);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		this.form = new TestHostForm(this.store, this.registry, this.gate, this.codec, this.properties);
		seedRun(this.store);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void saveSuspendedFailureConvergesEveryDraftToFailedTerminal() {
		FailingSaveStore failing = new FailingSaveStore();
		seedRun(failing);
		TestHostForm failingForm = new TestHostForm(failing, this.registry, this.gate, this.codec, this.properties);

		assertThat(failingForm.parkBatch(RUN_ID, history(), List.of(
				TestHostForm.call(CALL_1, "CURRENCY"), TestHostForm.call(CALL_2, "RATE")))).isFalse();

		List<PendingToolCall> pendings = failing.pendingsLenient(RUN_ID);
		assertThat(pendings).hasSize(2).allSatisfy(pending -> {
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
			assertThat(pending.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
			assertThat(pending.isExecuted()).isFalse();
		});
		assertThat(pendings).as("不能留下看不见的 PENDING 挡住续跑")
			.noneMatch(pending -> PendingToolCall.PENDING.equals(pending.getStatus()));
		verify(this.emitter, never()).suspended(any(), anyString(), anyString(), anyString());
		verify(this.gate, never()).publishRequestsForParkedBatch(anyString(), any());
	}

	@Test
	void nullPendingEntryIsSkippedWhenParkingAndLoggingIds() {
		RunStore mockStore = mock(RunStore.class);
		when(mockStore.get(RUN_ID)).thenReturn(new RunSnapshot());
		TestHostForm nullEntryForm = new TestHostForm(mockStore, this.registry, this.gate, this.codec, this.properties);
		List<PendingToolCall> pendings = new ArrayList<>();
		pendings.add(null);

		assertThat(nullEntryForm.parkBatch(RUN_ID, history(), pendings)).isTrue();
	}

	@Test
	void nullPendingEntryIsSkippedWhenConvergingAfterParkFailure() {
		RunStore failingStore = mock(RunStore.class);
		when(failingStore.get(RUN_ID)).thenReturn(new RunSnapshot());
		doThrow(new IllegalStateException("redis down")).when(failingStore).saveSuspended(
				anyString(), any(), any(), anyList(), anyList(), eq(this.codec), any());
		TestHostForm failingForm = new TestHostForm(failingStore, this.registry, this.gate, this.codec,
				this.properties);
		List<PendingToolCall> pendings = new ArrayList<>();
		pendings.add(null);

		assertThat(failingForm.parkBatch(RUN_ID, history(), pendings)).isFalse();
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private void seedRun(InMemoryRunStore target) {
		RunSnapshot snapshot = target.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId("deepseek-flash");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		target.save(snapshot);
	}

	private static List<Message> history() {
		return List.of(new UserMessage("导出 CNY"));
	}

	/** 只暴露 parkAll 的具体宿主：生产类不新增公开面。 */
	private static final class TestHostForm extends HostForm {

		private TestHostForm(com.example.configmgr.ai.run.RunStore store, RunRegistry registry, ConfirmGate gate,
				MessageJsonCodec codec, AiProperties properties) {
			super(store, registry, gate, codec, properties);
		}

		private boolean parkBatch(String runId, List<Message> history, List<PendingToolCall> pendings) {
			return shouldParkAll(runId, history, pendings);
		}

		private static PendingToolCall call(String toolCallId, String taskId) {
			String arguments = "{\"page\":\"export\",\"taskId\":" + taskId + "}";
			return frontendTool(toolCallId, AiToolNames.NAVIGATE_TO, arguments);
		}
	}

	/** 复现"写了一条或多条待决条目后快照写失败"的中间窗口。 */
	private static final class FailingSaveStore extends InMemoryRunStore {

		@Override
		public void saveSuspended(String runId, String assistantContent, String fullText, List<PendingToolCall> items,
				List<Message> history, MessageJsonCodec codec, Map<String, Object> assistantMetadata) {
			for (PendingToolCall item : items) {
				item.setRequestedAtMs(System.currentTimeMillis());
				putPending(runId, item);
			}
			throw new IllegalStateException("redis down");
		}
	}

}
