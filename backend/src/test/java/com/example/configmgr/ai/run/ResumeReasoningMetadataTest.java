package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 推理元数据的存储断言：{@code saveSuspended} 的 metadata 是完整不透明 JSON，落库/回读逐键相等。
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

}
