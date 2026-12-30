package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * <b>L-91：思考段（reasoning）帧契约</b>—— {@code SseChatEmitter} 侧的形态锁。
 *
 * <h2>为什么是"喂键"不是"加帧型"</h2>
 * 帧类型集仍是 16（{@code FrameTypeSetFrozenTest} 不动）：思考段复用既有的三段式边界
 * {@code message_start/message_end} 的 {@code kind=reasoning}，增量复用 {@code delta} 的
 * <b>additive 可选键</b> {@code kind}：
 * <ul>
 * <li>{@code kind} 缺省 = 正文 → <b>正文 delta 的键集合逐字不动</b>（老客户端/旧归档零影响）；</li>
 * <li>{@code kind='reasoning'} = 思考段增量。前端据它分流到 reasoning 段（{@code parts.ts}）。</li>
 * </ul>
 *
 * <h2>证红方式</h2>
 * <ul>
 * <li>给正文 {@code delta} 补一个恒为 {@code "text"} 的 kind ⇒ 本类第 1 条
 *     "正文 delta 不带 kind 键"变红（那是键集合扩张，不是零影响的增量）；</li>
 * <li>去掉 {@link SseChatEmitter#isReasoningEnded()} 在 {@code textStart/textEnd} 里的收口
 *     ⇒ 第 2/3 条的"思考段先闭合再开正文/收终帧"变红（帧序：思考段永远开着）。</li>
 * </ul>
 */
class SseChatEmitterReasoningFramesTest {

	private static final String RUN_ID = "run-reasoning";

	private final RunStore store = mock(RunStore.class);

	/** 归档面：当前由 FrameStore 拥有（RunStore 不再持有 events）。 */
	private final InMemoryFrameStore frames = new InMemoryFrameStore();

	/** 投递身份作用域：写出器按身份解析后才能归档/取号。 */
	private RequestContextUtils.SafeCloseable identity;

	private SseChatEmitter emitter;

	@BeforeEach
	void setUpEmitter() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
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
		this.emitter.isTextStarted();
		this.emitter.delta("答案是 2");
		this.emitter.isTextEnded(4);
		this.emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("start", "message_start", "delta", "delta", "message_end",
				"message_start", "delta", "message_end", "done");
		assertThat(archived).extracting(frame -> frame.get("seq")).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);

		// ① 思考段边界：kind=reasoning，消息身份同一份（T5 起 messageId 是协议事实）
		assertThat(archived.get(1)).containsEntry("kind", "reasoning")
				.containsEntry("messageId", "assistant-" + RUN_ID);
		assertThat(archived.get(4)).containsEntry("kind", "reasoning").containsEntry("chars", 4L)
				.containsEntry("messageId", "assistant-" + RUN_ID);

		// ② 思考 delta：kind=reasoning 且文本是思考原文
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("text", "先想");
		assertThat(archived.get(3)).containsEntry("kind", "reasoning").containsEntry("text", "一步");

		// ③ 正文 delta 的键集合逐字不动（additive 口径：老客户端读到的帧与本批之前完全一致）
		assertThat(archived.get(6)).doesNotContainKey("kind").containsEntry("text", "答案是 2");
		assertThat(archived.get(6).keySet()).containsExactlyInAnyOrder("type", "atMs", "messageId", "text", "runId",
				"seq");

		// ④ 正文段 chars 只数正文（思考文本不进正文对账）
		assertThat(((Number) archived.get(7).get("chars")).longValue()).isEqualTo(4L);
		assertThat(archived.get(7)).containsEntry("kind", "text");
	}

	@Test
	void openReasoningSegmentIsClosedBeforeTheBodyStarts() {
		this.emitter.reasoningDelta("想了想");
		this.emitter.isTextStarted();

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("message_start", "delta", "message_end", "message_start");
		assertThat(archived.get(0)).containsEntry("kind", "reasoning");
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("chars", 3L);
		assertThat(archived.get(3)).containsEntry("kind", "text");
	}

	@Test
	void pureReasoningTurnIsClosedByTheTerminalPath() {
		// 只吐思考、正文一个字都没有（思考中即收尾）：段边界也必须闭合，不能"开着段就下班"
		this.emitter.reasoningDelta("只想了没答");
		this.emitter.isTextEnded(0);
		this.emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", true));

		List<Map<String, Object>> archived = archivedFrames();

		assertThat(types(archived)).containsExactly("message_start", "delta", "message_end", "done");
		assertThat(archived.get(2)).containsEntry("kind", "reasoning").containsEntry("chars", 5L);
	}

	@Test
	void transcriptReasoningSegmentUsesRecordedFrameTimes() {
		this.emitter.reasoningDelta("先想");
		this.emitter.reasoningDelta("一步");
		this.emitter.isTextStarted();

		List<Map<String, Object>> archived = archivedFrames();
		org.springframework.test.util.ReflectionTestUtils.setField(this.emitter, "transcriptTimeline",
				new java.util.ArrayList<>());
		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments =
				this.emitter.transcriptSegments("history-reasoning", List.of(), "", "先想一步");

		assertThat(segments).hasSize(1);
		Map<String, Object> view = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.convertValue(segments.getFirst(), Map.class);
		assertThat(view).containsEntry("startedAt", String.valueOf(archived.get(1).get("atMs")))
				.containsEntry("endedAt", String.valueOf(archived.get(3).get("atMs")))
				.containsEntry("lastFrameAt", String.valueOf(archived.get(2).get("atMs")));
	}

	@Test
	void transcriptSegmentsTreatsNullEntryIdAsNullSafe() {
		this.emitter.reasoningDelta("先想");
		this.emitter.isTextStarted();
		org.springframework.test.util.ReflectionTestUtils.setField(this.emitter, "transcriptTimeline",
				new java.util.ArrayList<>());

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments =
				this.emitter.transcriptSegments(null, List.of(), "", "先想");

		assertThat(segments).hasSize(1);
	}

	@Test
	void localTranscriptMismatchLogsOnlySafeTimelineSummary() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
				.getLogger(SseChatEmitter.class);
		ch.qos.logback.classic.Level previousLevel = logger.getLevel();
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();
		logs.start();
		logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
		logger.addAppender(logs);
		try {
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId("call-safe");
			pending.setName("create_task");
			this.emitter.reasoningDelta("敏感实际思考正文");
			this.emitter.toolStart(pending);
			List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls = List.of(
					new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(
							"call-safe", "function", "create_task", "{}"));

			List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> result =
					this.emitter.transcriptSegments("entry-safe", calls, "", "敏感预期思考正文");

			assertThat(result).isNull();
			List<String> messages = logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
					.toList();
			assertThat(messages).anyMatch(message -> message.contains("local transcript candidate mismatch")
					&& message.contains("runId=" + RUN_ID) && message.contains("entryId=entry-safe")
					&& message.contains("expectedTextChars=0") && message.contains("expectedReasoningChars=8")
					&& message.contains("localSegments=2") && message.contains("kind=reasoning")
					&& message.contains("toolCallId=call-safe") && message.contains("messageBoundary=")
					&& message.contains("textChars=8") && message.contains("textChars=0"));
				assertThat(messages).anyMatch(message -> message.contains("summary=total=2")
						&& message.contains(":chars=8") && message.contains(":chars=0"));
			assertThat(String.join("\n", messages))
					.doesNotContain("敏感实际思考正文", "敏感预期思考正文", "{}");
		} finally {
			logger.detachAppender(logs);
			logger.setLevel(previousLevel);
		}
	}

	@Test
	void transcriptCandidateLogsResultCountsForNullAndNonEmpty() {
		try (CapturedEmitterLogs logs = new CapturedEmitterLogs()) {
			assertThat(this.emitter.transcriptSegments("missing-entry", List.of(), "", ""))
					.as("归档时间线为空且期望文本为空 ⇒ 完成但无段").isEmpty();

			SseChatEmitter unsupported = newEmitter(mock(FrameStore.class));
			assertThat(unsupported.transcriptSegments("missing-entry", List.of(), "正文", ""))
					.as("无归档读口且本地无匹配段 ⇒ null").isNull();

			this.emitter.reasoningDelta("先想一步");
			this.emitter.isTextStarted();
			org.springframework.test.util.ReflectionTestUtils.setField(this.emitter, "transcriptTimeline",
					new java.util.ArrayList<>());
			assertThat(this.emitter.transcriptSegments("history-reasoning", List.of(), "", "先想一步")).hasSize(1);

			List<String> messages = logs.messages();
			assertThat(messages).anyMatch(message -> message.contains("source=archive")
					&& message.contains("entryId=missing-entry") && message.contains("result=0"));
			assertThat(messages).anyMatch(message -> message.contains("source=local")
					&& message.contains("entryId=missing-entry") && message.contains("result=0"));
			assertThat(messages).anyMatch(message -> message.contains("source=archive-fallback")
					&& message.contains("entryId=missing-entry") && message.contains("result=0"));
			assertThat(messages).anyMatch(message -> message.contains("source=archive")
					&& message.contains("entryId=history-reasoning") && message.contains("result=1"));
		}
	}

	@Test
	void archiveTimelineSurvivesConcurrentFrameGenerationChurn() {
		String expectedReasoning = "r".repeat(311);
		this.frames.seed(RUN_ID,
				frame(Map.of("type", "delta", "kind", "reasoning", "text", expectedReasoning, "seq", 1L)),
				frame(Map.of("type", "tool_start", "toolCallId", "call-churn", "name", "create_task", "seq", 2L)));
		org.springframework.test.util.ReflectionTestUtils.setField(this.emitter, "transcriptTimeline",
				new java.util.ArrayList<>());

		java.util.concurrent.atomic.AtomicInteger hookCalls = new java.util.concurrent.atomic.AtomicInteger();
		Runnable[] hook = new Runnable[1];
		hook[0] = () -> {
			int call = hookCalls.incrementAndGet();
			if (call <= 2) {
				org.springframework.test.util.ReflectionTestUtils.invokeMethod(this.emitter,
						"recordTranscriptFrame",
						frame(Map.of("type", "delta", "text", "churn" + call, "seq", 100L + call)), 100L + call);
				this.frames.onNextRead(hook[0]);
			}
		};
		this.frames.onNextRead(hook[0]);

		List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls = List.of(
				new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(
						"call-churn", "function", "create_task", "{}"));
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
				.getLogger(SseChatEmitter.class);
		ch.qos.logback.classic.Level previousLevel = logger.getLevel();
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();
		logs.start();
		logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
		logger.addAppender(logs);
		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		try {
			segments = this.emitter.transcriptSegments("entry-churn", calls, "", expectedReasoning);
		} finally {
			logger.detachAppender(logs);
			logger.setLevel(previousLevel);
		}

		assertThat(hookCalls.get()).isEqualTo(3);
		assertThat(segments).isNotNull();
		assertThat(segments.stream().map(com.example.configmgr.ai.history.TranscriptEntry.SegmentView::kind).toList())
				.containsExactly("reasoning", "tool");
		assertThat(segments.stream().filter(segment -> "reasoning".equals(segment.kind()))
				.mapToInt(segment -> segment.text().length()).sum()).isEqualTo(311);
		assertThat(segments.stream().filter(segment -> "tool".equals(segment.kind()))
				.map(com.example.configmgr.ai.history.TranscriptEntry.SegmentView::toolCallId).toList())
				.containsExactly("call-churn");
		List<String> messages = logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
				.toList();
		assertThat(messages).anyMatch(message -> message.contains("transcript archive read runId=" + RUN_ID)
				&& message.contains("attempt=1/5") && message.contains("generationBefore=0")
				&& message.contains("generationAfter=1") && message.contains("frames=2"));
		assertThat(messages).anyMatch(message -> message.contains("transcript archive read runId=" + RUN_ID)
				&& message.contains("attempt=2/5") && message.contains("generationBefore=1")
				&& message.contains("generationAfter=2"));
		assertThat(messages).anyMatch(message -> message.contains("transcript archive timeline accepted runId=" + RUN_ID)
				&& message.contains("attempt=3"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable"));
	}

	@Test
	void createTaskToolReasoningUsesArchivedPrefixWhenLocalTimelineStartsAfterSuspension() {
		String expectedReasoning = "r".repeat(311);
		this.frames.seed(RUN_ID,
				frame(Map.of("type", "delta", "kind", "reasoning", "text", expectedReasoning, "seq", 1L)));
		org.springframework.test.util.ReflectionTestUtils.setField(this.emitter, "transcriptTimeline",
				new java.util.ArrayList<>());
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-suffix");
		pending.setName("create_task");
		this.emitter.toolStart(pending);

		List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls = List.of(
				new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(
						"call-suffix", "function", "create_task", "{}"));
		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments =
				this.emitter.transcriptSegments("entry-suffix", calls, "", expectedReasoning);

		assertThat(segments).isNotNull();
		assertThat(segments.stream().map(com.example.configmgr.ai.history.TranscriptEntry.SegmentView::kind).toList())
				.containsExactly("reasoning", "tool");
		assertThat(segments.stream().filter(segment -> "reasoning".equals(segment.kind()))
				.mapToInt(segment -> segment.text().length()).sum()).isEqualTo(311);
		assertThat(segments.stream().filter(segment -> "tool".equals(segment.kind()))
				.map(com.example.configmgr.ai.history.TranscriptEntry.SegmentView::toolCallId).toList())
				.containsExactly("call-suffix");
	}

	@Test
	void archiveTimelineExhaustsFiveGenerationChangesAndUsesLocalSnapshotWithoutWarn() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		SseChatEmitter emitter = newEmitter(controlled);
		emitter.isTextStarted();
		emitter.delta("正文");
		java.util.concurrent.atomic.AtomicInteger churn = new java.util.concurrent.atomic.AtomicInteger();
		Runnable[] hook = new Runnable[1];
		hook[0] = () -> {
			int call = churn.incrementAndGet();
			if (call <= 5) {
				org.springframework.test.util.ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
						frame(Map.of("type", "tool_start", "toolCallId", "churn-" + call, "name", "create_task",
								"seq", 100L + call)), 100L + call);
				controlled.onNextRead(hook[0]);
			}
		};
		controlled.onNextRead(hook[0]);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		List<ch.qos.logback.classic.spi.ILoggingEvent> events;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-exhaust", List.of(), "正文", "");
			messages = captured.messages();
			events = captured.events();
		}

		assertThat(segments).isNotNull();
		assertThat(segments).hasSize(1);
		assertThat(segments.getFirst().kind()).isEqualTo("text");
		assertThat(segments.getFirst().text()).isEqualTo("正文");
		assertThat(churn.get()).isEqualTo(5);
		assertThat(controlled.statusReads()).isEqualTo(5);
		assertThat(messages).filteredOn(message -> message.contains("transcript archive read runId=" + RUN_ID))
				.hasSize(5);
		assertThat(messages).filteredOn(message -> message.contains("transcript archive timeline generation changed"))
				.hasSize(5);
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline accepted"));
		assertThat(events).filteredOn(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN
				&& event.getFormattedMessage().contains("transcript archive")).isEmpty();
		assertThat(messages).anyMatch(message -> message.contains("using local transcript snapshot")
				&& message.contains("runId=" + RUN_ID) && message.contains("attempts=5"));
		List<?> localTimeline = (List<?>) org.springframework.test.util.ReflectionTestUtils.getField(emitter,
				"transcriptTimeline");
		assertThat(localTimeline).hasSize(6);
	}

	@Test
	void archiveTimelineLocalSnapshotCopiesMutableFieldsAndTextBuilders() throws Exception {
		ControllableFrameStore controlled = new ControllableFrameStore();
		SseChatEmitter emitter = newEmitter(controlled);
		emitter.isTextStarted();
		emitter.delta("正文");
		java.util.concurrent.atomic.AtomicInteger churn = new java.util.concurrent.atomic.AtomicInteger();
		Runnable[] hook = new Runnable[1];
		hook[0] = () -> {
			int call = churn.incrementAndGet();
			if (call <= 5) {
				org.springframework.test.util.ReflectionTestUtils.invokeMethod(emitter, "recordTranscriptFrame",
						frame(Map.of("type", "tool_start", "toolCallId", "churn-" + call, "name", "create_task",
								"seq", 100L + call)), 100L + call);
				controlled.onNextRead(hook[0]);
			}
		};
		controlled.onNextRead(hook[0]);

		java.util.Optional<?> result = (java.util.Optional<?>) org.springframework.test.util.ReflectionTestUtils
				.invokeMethod(emitter, "archivedTranscriptTimeline");
		assertThat(result).isPresent();
		Object archived = result.orElseThrow();
		java.lang.reflect.Method segmentsMethod = archived.getClass().getDeclaredMethod("segments");
		segmentsMethod.setAccessible(true);
		List<?> snapshot = (List<?>) segmentsMethod.invoke(archived);
		List<?> local = (List<?>) org.springframework.test.util.ReflectionTestUtils.getField(emitter,
				"transcriptTimeline");
		assertThat(snapshot).hasSize(6);
		for (int index = 0; index < snapshot.size(); index++) {
			Object copied = snapshot.get(index);
			Object original = local.get(index);
			assertThat(copied).isNotSameAs(original);
			Object copiedText = org.springframework.test.util.ReflectionTestUtils.getField(copied, "text");
			Object originalText = org.springframework.test.util.ReflectionTestUtils.getField(original, "text");
			if (originalText != null) {
				assertThat(copiedText).isNotSameAs(originalText);
				assertThat(((StringBuilder) copiedText).toString())
						.isEqualTo(((StringBuilder) originalText).toString());
			}
			assertThat(org.springframework.test.util.ReflectionTestUtils.getField(copied, "startedAt"))
					.isEqualTo(org.springframework.test.util.ReflectionTestUtils.getField(original, "startedAt"));
			assertThat(org.springframework.test.util.ReflectionTestUtils.getField(copied, "lastFrameAt"))
					.isEqualTo(org.springframework.test.util.ReflectionTestUtils.getField(original, "lastFrameAt"));
		}
		Object copiedText = org.springframework.test.util.ReflectionTestUtils.getField(snapshot.getFirst(), "text");
		((StringBuilder) copiedText).append("-mutated");
		org.springframework.test.util.ReflectionTestUtils.setField(snapshot.getFirst(), "entryId", "mutated");
		org.springframework.test.util.ReflectionTestUtils.setField(snapshot.getFirst(), "messageBoundary", true);
		assertThat(((StringBuilder) org.springframework.test.util.ReflectionTestUtils.getField(local.getFirst(),
				"text")).toString()).isEqualTo("正文");
		assertThat(org.springframework.test.util.ReflectionTestUtils.getField(local.getFirst(), "entryId")).isNull();
		assertThat(org.springframework.test.util.ReflectionTestUtils.getField(local.getFirst(), "messageBoundary"))
				.isEqualTo(false);
		assertThat(churn.get()).isEqualTo(5);
	}

	@Test
	void archiveTimelineNonGenerationFailureDoesNotFallbackToLocalSnapshot() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		controlled.respond(() -> new FrameStore.ReadResult(archivedReasoningAndTool("call-degraded-local"), true,
				false, 0L, 0L));
		SseChatEmitter emitter = newEmitter(controlled);
		emitter.reasoningDelta("r".repeat(311));
		emitter.isTextStarted();
		emitter.delta("正文");

		String archivedFullText;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			archivedFullText = emitter.archivedTranscriptFullText();
			messages = captured.messages();
		}

		assertThat(archivedFullText).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive metadata incomplete")
				&& message.contains("degraded=true") && message.contains("truncated=false"));
		assertThat(messages).noneMatch(message -> message.contains("using local transcript snapshot")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
	}

	@Test
	void archiveTimelineDegradedTerminatesAfterSingleReadWithoutBackoff() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		controlled.respond(() -> new FrameStore.ReadResult(archivedReasoningAndTool("call-degraded"), true, false, 0L, 0L));
		SseChatEmitter emitter = newEmitter(controlled);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-degraded", toolCalls("call-degraded"), "", "r".repeat(311));
			messages = captured.messages();
		}

		assertThat(segments).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive metadata incomplete")
				&& message.contains("degraded=true") && message.contains("truncated=false"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
	}

	@Test
	void archiveTimelineTruncatedTerminatesAfterSingleReadWithoutBackoff() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		controlled.respond(() -> new FrameStore.ReadResult(archivedReasoningAndTool("call-truncated"), false, true, 0L, 0L));
		SseChatEmitter emitter = newEmitter(controlled);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-truncated", toolCalls("call-truncated"), "", "r".repeat(311));
			messages = captured.messages();
		}

		assertThat(segments).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive metadata incomplete")
				&& message.contains("degraded=false") && message.contains("truncated=true"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
	}

	@Test
	void archiveTimelineReadNullTerminatesAfterSingleReadWithoutBackoff() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		controlled.respond(() -> null);
		SseChatEmitter emitter = newEmitter(controlled);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-read-null", toolCalls("call-read-null"), "", "r".repeat(311));
			messages = captured.messages();
		}

		assertThat(segments).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive metadata incomplete")
				&& message.contains("degraded=true") && message.contains("truncated=true"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
	}

	@Test
	void archiveTimelineInvalidSeqTerminatesAfterSingleReadWithoutBackoff() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		List<Map<String, Object>> frames = new java.util.ArrayList<>(archivedReasoningAndTool("call-invalid-seq"));
		frames.add(frame(Map.of("type", "delta", "text", "bad", "seq", 0L)));
		controlled.respond(() -> new FrameStore.ReadResult(frames, false, false, 0L, 0L));
		SseChatEmitter emitter = newEmitter(controlled);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-invalid-seq", toolCalls("call-invalid-seq"), "",
					"r".repeat(311));
			messages = captured.messages();
		}

		assertThat(segments).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive invalid raw frame")
				&& message.contains("attempt=1") && message.contains("seq=0"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
	}

	@Test
	void archiveTimelineReadFailureTerminatesAfterSingleReadWithoutBackoff() {
		ControllableFrameStore controlled = new ControllableFrameStore();
		controlled.respond(() -> {
			throw new IllegalStateException("archive read boom");
		});
		SseChatEmitter emitter = newEmitter(controlled);

		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments;
		List<String> messages;
		try (CapturedEmitterLogs captured = new CapturedEmitterLogs()) {
			segments = emitter.transcriptSegments("entry-read-failure", toolCalls("call-read-failure"), "",
					"r".repeat(311));
			messages = captured.messages();
		}

		assertThat(segments).isNull();
		assertThat(controlled.statusReads()).isEqualTo(1);
		assertThat(messages).anyMatch(message -> message.contains("transcript timeline archive metadata read failed")
				&& message.contains("runId=" + RUN_ID) && message.contains("stage=timeline_meta"));
		assertThat(messages).noneMatch(message -> message.contains("transcript archive timeline unavailable")
				|| message.contains("transcript archive timeline generation changed")
				|| message.contains("transcript archive timeline accepted"));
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
		List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls = List.of(
				new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(
						"call-coalesced", "function", "create_task", "{}"));
		assertThat(this.emitter.transcriptSegments("entry-coalesced", calls, "", expected)).isNotNull();
	}

	@Test
	void bufferedReasoningFlushesBeforeBodyAndNormalDone() {
		FrameWire wire = FrameWire.attachTo(this.emitter);
		String expected = emitChunks(this.emitter, "x", 65);
		this.emitter.isTextStarted();
		this.emitter.delta("正文");
		this.emitter.isTextEnded(2);
		this.emitter.done(Map.of(), "test-model", Map.of("cancelled", false));

		List<Map<String, Object>> live = wire.frames();
		List<Map<String, Object>> tail = live.subList(live.size() - 6, live.size());
		assertThat(types(tail)).containsExactly("delta", "message_end", "message_start", "delta", "message_end", "done");
		assertThat(tail.get(0)).containsEntry("kind", "reasoning").containsEntry("text", "x");
		assertThat(tail.get(1)).containsEntry("kind", "reasoning").containsEntry("chars", (long) expected.length());
		assertThat(tail.get(2)).containsEntry("kind", "text");
		assertThat(tail.get(3)).containsEntry("text", "正文").doesNotContainKey("kind");
		assertThat(tail.get(4)).containsEntry("kind", "text");
		assertThat(tail.get(5)).containsEntry("cancelled", false);
		assertThat(reasoningText(live)).isEqualTo(expected);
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
		unicodeEmitter.isReasoningEnded();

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
		// 上游每帧都带 reasoning_content=""（spring-ai 缺省占位）：不得每帧发一个空思考 delta
		this.emitter.reasoningDelta("");
		this.emitter.reasoningDelta(null);

		assertThat(archivedFrames()).isEmpty();
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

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

	private static List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> toolCalls(String toolCallId) {
		return List.of(new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(
				toolCallId, "function", "create_task", "{}"));
	}

	private static List<Map<String, Object>> archivedReasoningAndTool(String toolCallId) {
		return List.of(
				frame(Map.of("type", "delta", "kind", "reasoning", "text", "r".repeat(311), "seq", 1L)),
				frame(Map.of("type", "tool_start", "toolCallId", toolCallId, "name", "create_task", "seq", 2L)));
	}

	private SseChatEmitter newEmitter(FrameStore frameStore) {
		return new SseChatEmitter(RUN_ID, this.store, frameStore, Runnable::run, 256,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
	}

	private static final class CapturedEmitterLogs implements AutoCloseable {

		private final ch.qos.logback.classic.Logger logger;
		private final ch.qos.logback.classic.Level previousLevel;
		private final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();

		CapturedEmitterLogs() {
			this.logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SseChatEmitter.class);
			this.previousLevel = this.logger.getLevel();
			this.logs.start();
			this.logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
			this.logger.addAppender(this.logs);
		}

		List<String> messages() {
			return this.logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
		}

		List<ch.qos.logback.classic.spi.ILoggingEvent> events() {
			return List.copyOf(this.logs.list);
		}

		@Override
		public void close() {
			this.logger.detachAppender(this.logs);
			this.logger.setLevel(this.previousLevel);
		}
	}

	private static final class ControllableFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate = new InMemoryFrameStore();
		private final java.util.concurrent.atomic.AtomicInteger statusReads =
				new java.util.concurrent.atomic.AtomicInteger();
		private volatile java.util.function.Supplier<FrameStore.ReadResult> statusResponse;

		@Override
		public long nextSeq(String runId) {
			return this.delegate.nextSeq(runId);
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			this.delegate.append(runId, frame);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			return this.delegate.appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public long lastSeq(String runId) {
			return this.delegate.lastSeq(runId);
		}

		@Override
		public FrameStore.ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			this.statusReads.incrementAndGet();
			java.util.function.Supplier<FrameStore.ReadResult> response = this.statusResponse;
			return response == null
					? new FrameStore.ReadResult(readFrom(runId, afterSeq, limit), false, false, 0L, 0L)
					: response.get();
		}

		/**
		 * 归档时间线先探元数据再读原文：这里把可控响应同时暴露给两个口，
		 * 保持“一次归档读”的计数与降级/截断/异常语义。
		 */
		@Override
		public FrameStore.ReadResult replayMeta(String runId, long afterSeq) {
			this.statusReads.incrementAndGet();
			java.util.function.Supplier<FrameStore.ReadResult> response = this.statusResponse;
			if (response == null) {
				return new FrameStore.ReadResult(List.of(), false, false, 0L, 0L);
			}
			FrameStore.ReadResult result = response.get();
			return result == null ? new FrameStore.ReadResult(List.of(), true, true, 0L, 0L) : result;
		}

		@Override
		public java.util.OptionalLong lastSeqIfKnown(String runId) {
			return this.delegate.lastSeqIfKnown(runId);
		}

		@Override
		public List<FrameStore.RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			java.util.function.Supplier<FrameStore.ReadResult> response = this.statusResponse;
			if (response == null) {
				return this.delegate.readRawFrom(runId, afterSeq, limit);
			}
			FrameStore.ReadResult result = response.get();
			return result == null ? null : rawFramesOf(result.frames());
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			java.util.function.Supplier<FrameStore.ReadResult> response = this.statusResponse;
			if (response == null) {
				return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
			}
			FrameStore.ReadResult result = response.get();
			if (result == null) {
				return new RawReadResult(List.of(), true);
			}
			return new RawReadResult(rawFramesOf(result.frames()), result.degraded());
		}

		@Override
		public FrameStore.RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
		}

		@Override
		public void forget(String runId) {
			this.delegate.forget(runId);
		}

		private static List<FrameStore.RawFrame> rawFramesOf(List<Map<String, Object>> frames) {
			List<FrameStore.RawFrame> raw = new java.util.ArrayList<>();
			for (Map<String, Object> frame : frames) {
				Object seq = frame.get("seq");
				long value = seq instanceof Number number ? number.longValue() : 0L;
				try {
					raw.add(new FrameStore.RawFrame(value,
							com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(frame)));
				}
				catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
					throw new IllegalStateException("raw frame serialization failed", ex);
				}
			}
			return raw;
		}

		void respond(java.util.function.Supplier<FrameStore.ReadResult> response) {
			this.statusResponse = response;
		}

		void onNextRead(Runnable hook) {
			this.delegate.onNextRead(hook);
		}

		@SafeVarargs
		final void seed(String runId, Map<String, Object>... frames) {
			this.delegate.seed(runId, frames);
		}

		int statusReads() {
			return this.statusReads.get();
		}
	}

	private static Map<String, Object> frame(Map<String, Object> values) {
		Map<String, Object> frame = new java.util.LinkedHashMap<>(values);
		frame.putIfAbsent("atMs", 1_000L);
		return frame;
	}

	/**
	 * 归档帧（当前由注入的 {@link FrameStore} 拥有）：与实时投递的是同一份出帧逻辑产物。
	 */
	private List<Map<String, Object>> archivedFrames() {
		return this.frames.readFrom(RUN_ID, 0L, 0);
	}

}
