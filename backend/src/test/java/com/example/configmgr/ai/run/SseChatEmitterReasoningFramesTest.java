package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>L-91：思考段（reasoning）帧契约</b>—— {@code SseChatEmitter} 侧的形态锁，以及现行
 * {@link UiRunProjector} 时间线的思考/正文顺序与计时。
 *
 * <p>本类只保留仍有效的 emitter 形态与投影语义；旧 archiveTimeline 修复循环/诊断日志
 * （local transcript mismatch / candidate 计数 / 归档前缀回看）已随生产删除，不再恢复。
 */
class SseChatEmitterReasoningFramesTest {

	private static final String RUN_ID = "run-reasoning";

	private final RunStore store = org.mockito.Mockito.mock(RunStore.class);

	/** 归档面：当前由 FrameStore 拥有（RunStore 不再持有 events）。 */
	private final InMemoryFrameStore frames = new InMemoryFrameStore();

	/** 投递身份作用域：写出器按身份解析后才能归档/取号。 */
	private RequestContextUtils.SafeCloseable identity;

	private SseChatEmitter emitter;

	@BeforeEach
	void setUpEmitter() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		UiSnapshotTestWiring.readSnapshotsFrom(this.store, this.frames);
		this.emitter = newEmitter(RUN_ID, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void reasoningSegmentIsASeparateClosedSegmentAndTextDeltasKeepTheOldKeySet() {
		this.emitter.start("s-1");
		this.emitter.reasoningDelta("先想");
		this.emitter.reasoningDelta("一步");
		this.emitter.textStart();
		this.emitter.delta("答案是 2");
		this.emitter.textEnd(4);
		this.emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("start", "message_start", "delta", "delta", "message_end",
				"message_start", "delta", "message_end", "done");
		assertThat(archived).extracting(frame -> frame.get("seq")).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);

		assertThat(archived.get(1)).containsEntry("kind", "reasoning")
				.containsEntry("messageId", "assistant-" + RUN_ID);
		assertThat(archived.get(4)).containsEntry("kind", "reasoning").containsEntry("chars", 4L)
				.containsEntry("messageId", "assistant-" + RUN_ID);
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("text", "先想");
		assertThat(archived.get(3)).containsEntry("kind", "reasoning").containsEntry("text", "一步");
		assertThat(archived.get(6)).doesNotContainKey("kind").containsEntry("text", "答案是 2");
		assertThat(archived.get(6).keySet()).containsExactlyInAnyOrder("type", "atMs", "messageId", "text", "runId",
				"seq");
		assertThat(((Number) archived.get(7).get("chars")).longValue()).isEqualTo(4L);
		assertThat(archived.get(7)).containsEntry("kind", "text");
	}

	@Test
	void openReasoningSegmentIsClosedBeforeTheBodyStarts() {
		this.emitter.reasoningDelta("想了想");
		this.emitter.textStart();

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("message_start", "delta", "message_end", "message_start");
		assertThat(archived.get(0)).containsEntry("kind", "reasoning");
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("chars", 3L);
		assertThat(archived.get(3)).containsEntry("kind", "text");
	}

	@Test
	void pureReasoningTurnIsClosedByTheTerminalPath() {
		this.emitter.reasoningDelta("只想了没答");
		this.emitter.textEnd(0);
		this.emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", true));

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("message_start", "delta", "message_end", "done");
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("chars", 5L);
	}

	@Test
	void fragmentedReasoningIsCoalescedWithoutLosingTextOrToolOrdering() {
		String chunk = "abcd";
		String expected = chunk.repeat(400);
		for (int index = 0; index < 400; index++) {
			this.emitter.reasoningDelta(chunk);
		}
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-coalesced");
		pending.setName("create_task");
		this.emitter.toolStart(pending);

		List<Map<String, Object>> archived = archivedFrames();
		List<Map<String, Object>> reasoning = archived.stream()
				.filter(frame -> "delta".equals(frame.get("type")) && "reasoning".equals(frame.get("kind"))).toList();
		assertThat(reasoning).hasSizeLessThan(100);
		assertThat(reasoning.stream().map(frame -> frame.get("text").toString()).reduce("", String::concat))
				.isEqualTo(expected);
		assertThat(reasoning.getLast().get("seq")).isEqualTo(archived.get(archived.size() - 2).get("seq"));
		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("call-coalesced", "function", "create_task", "{}"));
		assertThat(this.emitter.transcriptSegments("entry-coalesced", calls, "", expected)).isNotNull();
	}

	@Test
	void bufferedReasoningFlushesBeforeHeartbeatErrorAndCancelledDone() {
		FrameWire heartbeatWire = FrameWire.attachTo(this.emitter);
		String heartbeatExpected = emitChunks(this.emitter, "h", 65);
		this.emitter.heartbeat(Map.of("phase", "streaming"));
		List<Map<String, Object>> heartbeat = heartbeatWire.frames();
		assertThat(types(heartbeat.subList(heartbeat.size() - 2, heartbeat.size())))
				.containsExactly("delta", "heartbeat");
		assertThat(reasoningText(heartbeat)).isEqualTo(heartbeatExpected);

		SseChatEmitter errorEmitter = newEmitter("run-reasoning-error", AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES);
		FrameWire errorWire = FrameWire.attachTo(errorEmitter);
		String errorExpected = emitChunks(errorEmitter, "e", 65);
		errorEmitter.error("TEST_ERROR", "failed");
		List<Map<String, Object>> error = errorWire.frames();
		assertThat(types(error.subList(error.size() - 2, error.size()))).containsExactly("delta", "error");
		assertThat(error.getLast()).containsEntry("code", "TEST_ERROR");
		assertThat(reasoningText(error)).isEqualTo(errorExpected);

		SseChatEmitter cancelEmitter = newEmitter("run-reasoning-cancel", AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES);
		FrameWire cancelWire = FrameWire.attachTo(cancelEmitter);
		String cancelExpected = emitChunks(cancelEmitter, "c", 65);
		cancelEmitter.done(Map.of(), "test-model", Map.of("cancelled", true));
		List<Map<String, Object>> cancelled = cancelWire.frames();
		assertThat(types(cancelled.subList(cancelled.size() - 2, cancelled.size()))).containsExactly("delta", "done");
		assertThat(cancelled.getLast()).containsEntry("cancelled", true);
		assertThat(reasoningText(cancelled)).isEqualTo(cancelExpected);
	}

	@Test
	void coalescingAndFrameSplittingPreserveUnicodeGraphemes() {
		SseChatEmitter unicodeEmitter = newEmitter("run-reasoning-unicode", FrameSizeLimiter.MIN_FRAME_BYTES);
		String chunk = "😀e\u0301";
		String expected = emitChunks(unicodeEmitter, chunk, 1000);
		unicodeEmitter.reasoningEnd();

		List<Map<String, Object>> reasoning = this.frames.readFrom("run-reasoning-unicode", 0L, 0).stream()
				.filter(frame -> "delta".equals(frame.get("type")) && "reasoning".equals(frame.get("kind"))).toList();
		assertThat(reasoning).hasSizeLessThan(1000).hasSizeGreaterThan(72);
		assertThat(reasoningText(reasoning)).isEqualTo(expected);
		for (Map<String, Object> frame : reasoning) {
			String text = frame.get("text").toString();
			assertThat(Character.isLowSurrogate(text.charAt(0))).isFalse();
			assertThat(Character.isHighSurrogate(text.charAt(text.length() - 1))).isFalse();
			assertThat(text).doesNotStartWith("\u0301");
		}
	}

	@Test
	void emptyReasoningChunkEmitsNoFrame() {
		this.emitter.reasoningDelta("");
		this.emitter.reasoningDelta(null);

		assertThat(archivedFrames()).isEmpty();
	}

	@Test
	void projectorReasoningSegmentUsesRecordedFrameTimes() {
		this.emitter.reasoningDelta("先想");
		this.emitter.reasoningDelta("一步");
		this.emitter.textStart();

		List<Map<String, Object>> archived = archivedFrames();
		List<TranscriptEntry> entries = this.emitter.projector().terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "问", 600L, 500L));
		TranscriptEntry assistant = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind()) && "先想一步".equals(entry.reasoning()))
			.findFirst().orElseThrow();
		TranscriptEntry.SegmentView reasoning = assistant.segments().stream()
			.filter(segment -> "reasoning".equals(segment.kind())).findFirst().orElseThrow();

		assertThat(reasoning.startedAt()).isEqualTo(archived.get(1).get("atMs"));
		assertThat(reasoning.endedAt()).isEqualTo(archived.get(3).get("atMs"));
		assertThat(reasoning.lastFrameAt()).isEqualTo(archived.get(2).get("atMs"));
	}

	@Test
	void projectorBufferedReasoningKeepsReasoningThenBodyOrder() {
		FrameWire wire = FrameWire.attachTo(this.emitter);
		String expected = emitChunks(this.emitter, "x", 65);
		this.emitter.textStart();
		this.emitter.delta("正文");
		this.emitter.textEnd(2);
		this.emitter.done(Map.of(), "test-model", Map.of("cancelled", false));

		List<Map<String, Object>> frames = wire.frames();
		int tail = frames.size() - 5;
		assertThat(types(frames.subList(tail, frames.size()))).as("done 前尾帧序")
			.containsExactly("message_end", "message_start", "delta", "message_end", "done");
		assertThat(reasoningText(frames)).isEqualTo(expected);
		assertThat(frames.get(tail)).containsEntry("kind", "reasoning").containsEntry("chars", "65");
		assertThat(frames.get(tail + 1)).containsEntry("kind", "text");
		assertThat(frames.get(tail + 2)).doesNotContainKey("kind").containsEntry("text", "正文");
		assertThat(frames.get(tail + 3)).containsEntry("kind", "text").containsEntry("chars", 2L);
		assertThat(frames.get(tail + 4)).containsEntry("type", "done").containsEntry("cancelled", false);

		List<TranscriptEntry> entries = this.emitter.projector().terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "问", 600L, 500L));
		TranscriptEntry assistant = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind())).findFirst().orElseThrow();

		assertThat(assistant.reasoning()).isEqualTo(expected);
		assertThat(assistant.text()).isEqualTo("正文");
		assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text");
		assertThat(assistant.segments().getFirst().text()).isEqualTo(expected);
	}

	@Test
	void transcriptSegmentsReturnsEmptyForNoMatchAndClaimsTheUnclaimedToolTailGroupOnce() {
		assertThat(this.emitter.transcriptSegments("entry-none", List.of(), "", ""))
			.as("空时间线且无已认领段")
			.isEmpty();

		PendingToolCall first = pending("call-tail-1");
		this.emitter.toolStart(first);
		this.emitter.reasoningDelta("先想一步");
		this.emitter.textStart();
		this.emitter.delta("正文");
		this.emitter.toolStart(pending("call-tail-2"));

		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("call-tail-1", "function", "list_tasks", "{}"),
				new TranscriptEntry.ToolCallView("call-tail-2", "function", "list_tasks", "{}"));
		List<TranscriptEntry.SegmentView> claimed = this.emitter.transcriptSegments("entry-tail", calls,
				"正文", "先想一步");

		assertThat(claimed).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("tool", "reasoning", "text", "tool");
		assertThat(claimed.get(0).text()).isNull();
		assertThat(claimed.get(1).text()).isEqualTo("先想一步");
		assertThat(claimed.get(2).text()).isEqualTo("正文");
		assertThat(claimed.get(3).text()).isNull();
		assertThat(claimed.stream().filter(segment -> "tool".equals(segment.kind()))
			.map(TranscriptEntry.SegmentView::toolCallId).toList())
			.containsExactly("call-tail-1", "call-tail-2");

		List<TranscriptEntry.SegmentView> again = this.emitter.transcriptSegments("entry-tail", calls,
				"正文", "先想一步");
		assertThat(again).as("已认领后原样返回，不重复认领").isEqualTo(claimed);
		assertThat(this.emitter.transcriptSegments("entry-other", calls, "", ""))
			.as("已认领段不得被其他 entryId 再次认领")
			.isEmpty();
	}

	@Test
	void projectorCreateTaskTimelineUsesCurrentProjectionWithoutArchivedPrefix() {
		this.emitter.reasoningDelta("模型思考一");
		this.emitter.textStart();
		this.emitter.delta("模型正文一");
		this.emitter.textEnd(5);
		this.emitter.toolStart(pending("model-1"));
		this.emitter.reasoningDelta("模型思考二");
		this.emitter.textStart();
		this.emitter.delta("模型正文二");
		this.emitter.textEnd(5);
		this.emitter.toolStart(pending("model-2"));

		List<TranscriptEntry> entries = this.emitter.projector().terminalEntries(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "问", 600L, 500L));
		List<TranscriptEntry> assistants = entries.stream()
			.filter(entry -> "assistant".equals(entry.kind())).toList();

		assertThat(assistants).hasSize(2);
		assertThat(assistants.get(0).reasoning()).isEqualTo("模型思考一");
		assertThat(assistants.get(0).text()).isEqualTo("模型正文一");
		assertThat(assistants.get(0).segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(assistants.get(0).toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("model-1"));
		assertThat(assistants.get(1).reasoning()).isEqualTo("模型思考二");
		assertThat(assistants.get(1).text()).isEqualTo("模型正文二");
		assertThat(assistants.get(1).segments()).extracting(TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "text", "tool");
		assertThat(assistants.get(1).toolCalls()).singleElement()
			.satisfies(call -> assertThat(call.id()).isEqualTo("model-2"));
	}

	private static PendingToolCall pending(String toolCallId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("list_tasks");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static List<String> types(List<Map<String, Object>> frames) {
		return frames.stream().map(frame -> String.valueOf(frame.get("type"))).toList();
	}

	private SseChatEmitter newEmitter(String runId, int maxFrameBytes) {
		return new SseChatEmitter(runId, this.store, this.frames, Runnable::run, 256,
				maxFrameBytes, SseWriteBudget.direct(), null, null, null);
	}

	private static String emitChunks(SseChatEmitter emitter, String chunk, int count) {
		for (int index = 0; index < count; index++) {
			emitter.reasoningDelta(chunk);
		}
		return chunk.repeat(count);
	}

	private static String reasoningText(List<Map<String, Object>> frames) {
		return frames.stream()
				.filter(frame -> "delta".equals(frame.get("type")) && "reasoning".equals(frame.get("kind")))
				.map(frame -> frame.get("text").toString()).reduce("", String::concat);
	}

	private List<Map<String, Object>> archivedFrames() {
		return this.frames.readFrom(RUN_ID, 0L, 0);
	}
}
