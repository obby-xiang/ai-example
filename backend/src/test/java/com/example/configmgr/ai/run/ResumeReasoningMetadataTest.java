package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.context.ContextEstimator;
import com.example.configmgr.ai.context.MemoryWindow;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>推理元数据的存储与预算口径</b>（B3d 后保留的断言）。
 *
 * <p>旧 {@code ResumeService#rebuildAssistant} 的续跑重建链已随 B3d 删除；本类只保留仍属于
 * {@link RunStore#saveSuspended} 与上下文预算面的断言：
 * <ul>
 * <li>外置的是<b>完整 metadata map</b>（不透明；嵌套 map/list/未知键一律原样保留），不解析、不截断；</li>
 * <li>旧 5 参 {@code saveSuspended} 不写 metadata：getter 归一空 map，present=false；</li>
 * <li>预算面：reasoning 体量由既有估算计入（{@link ContextEstimator}），淘汰仍按整轮
 * （{@link MemoryWindow}），不得把 assistant(tool_calls) 与它的 tool 响应拆开。</li>
 * </ul>
 */
class ResumeReasoningMetadataTest {

	private static final String SESSION_ID = "s-reasoning-resume";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "reasoning-resume");

	private static final String CALL_ID = "call-reasoning-1";

	private static final String ARGS = "{\"taskId\":9}";

	private static final String RESULT = "导出已启动（作业 #7788）";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	/** 存储层：{@code saveSuspended} 的 metadata 是<b>不透明 JSON</b>，落库/回读逐键相等。 */
	@Test
	void saveSuspendedPersistsTheWholeMetadataMapOpaquely() throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			this.store.save(snapshot);
			Map<String, Object> metadata = new LinkedHashMap<>();
			metadata.put("reasoningContent", "思考");
			metadata.put("encryptedContent", "opaque==");
			metadata.put("nested", Map.of("a", List.of(1, 2, 3)));

			this.store.saveSuspended(RUN_ID, "", List.of(entry()), List.of(new UserMessage("问题")), this.codec,
					metadata);

			RunSnapshot stored = this.store.get(RUN_ID);
			assertThat(stored.getAssistantMetadata()).containsAllEntriesOf(metadata);
			String json = this.mapper.writeValueAsString(stored);
			RunSnapshot readBack = this.mapper.readValue(json, RunSnapshot.class);
			assertThat(readBack.getAssistantMetadata()).as("未知键/嵌套结构过的就是纯 JSON 往返")
				.containsAllEntriesOf(metadata);
		}
	}

	/** 旧 5 参 {@code saveSuspended} 不写 metadata：getter 归一空 map，present=false（"没有"与"有但为空"不混）。 */
	@Test
	void oldSaveSuspendedSignatureLeavesMetadataAbsent() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			this.store.save(snapshot);

			this.store.saveSuspended(RUN_ID, "", List.of(entry()), List.of(new UserMessage("问题")), this.codec);

			RunSnapshot stored = this.store.get(RUN_ID);
			assertThat(stored.getAssistantMetadata()).isEmpty();
			assertThat(stored.isAssistantMetadataPresent()).isFalse();
		}
	}

	/** 预算面：reasoning 计入估算（不做部分文本截断），整轮淘汰也不拆 assistant/tool 配对。 */
	@Test
	void reasoningIsCountedInTheEstimateAndWindowKeepsToolPairs() {
		String reasoning = "想".repeat(4000);
		AssistantMessage withReasoning = AssistantMessage.builder()
			.content("")
			.properties(Map.of("reasoningContent", reasoning))
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "start_export", ARGS)))
			.build();
		AssistantMessage withoutReasoning = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "start_export", ARGS)))
			.build();
		assertThat(ContextEstimator.estimateMessage(withReasoning))
			.as("reasoning 全文计入估算（不截断、不按 provider 分支）")
			.isGreaterThan(ContextEstimator.estimateMessage(withoutReasoning) + 1000);

		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("老问题"));
		history.add(new UserMessage("新问题"));
		history.add(withReasoning);
		history.add(ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse(CALL_ID, "start_export", RESULT)))
			.build());
		history.add(new AssistantMessage("已完成"));

		MemoryWindow.Plan plan = MemoryWindow.plan(history, new MemoryWindow.Budget(200, 1, 40, 0), Set.of());
		assertThat(plan.messages()).as("淘汰按整轮：窗口首条不得是孤立的 TOOL")
			.isNotEmpty();
		assertThat(plan.messages().get(0).getMessageType()).isNotEqualTo(MessageType.TOOL);
		int assistantAt = indexOfToolCall(plan.messages());
		if (assistantAt >= 0) {
			assertThat(plan.messages().get(assistantAt + 1)).as("保住 assistant(tool_calls) 就必须保住它的 tool 响应")
				.isInstanceOf(ToolResponseMessage.class);
		}
	}

	private static PendingToolCall entry() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("start_export");
		pending.setType("function");
		pending.setArguments(ARGS);
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText(RESULT);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		return pending;
	}

	private static int indexOfToolCall(List<Message> history) {
		for (int i = 0; i < history.size(); i++) {
			if (history.get(i) instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
				return i;
			}
		}
		return -1;
	}

}
