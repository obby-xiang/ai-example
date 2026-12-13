package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 唯一 UI 投影 {@link UiRunProjector}：有序 parts、工具参数/结果/预检、pending 自包含字段、
 * 归档成功才投影、投影写入与快照读取同锁。
 */
class UiRunProjectorTest {

	private static final String SESSION_ID = "s-ui";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "ui");

	@Test
	void recordsToolArgsResultPreflightAndDecisionInFrameOrder() {
		UiRunProjector projector = new UiRunProjector("run-1");
		projector.recordFrame(frame("start", Map.of("sessionId", "session-1")), 1L);
		projector.recordFrame(frame("delta", Map.of("kind", "reasoning", "text", "想")), 2L);
		projector.recordFrame(frame("message_end", Map.of("kind", "reasoning", "chars", 1)), 3L);
		projector.recordFrame(frame("delta", Map.of("text", "答")), 4L);
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-1", "name", "create_task",
				"kind", "CONFIRM", "args", "{\"a\":1}")), 5L);
		projector.recordFrame(frame("confirm_request", Map.of("toolCallId", "call-1", "name", "create_task",
				"args", "{\"a\":1}", "preflight", Map.of("target", Map.of("title", "任务")))), 6L);
		projector.recordFrame(frame("confirm_decision", Map.of("toolCallId", "call-1",
				"decision", "approved", "status", "APPROVED")), 7L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-1", "status", "EXECUTED",
				"outcome", "ok", "result", "已创建 3 项")), 8L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);

		assertThat(snapshot.coveredSeq()).isEqualTo(8L);
		assertThat(snapshot.tenantId()).isEqualTo(1L);
		assertThat(snapshot.userId()).isEqualTo(101L);
		assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::kind)
			.as("parts 必须按帧序：思考段、正文段、工具段").containsExactly("reasoning", "text", "tool");
		UiRunSnapshot.Part tool = snapshot.parts().getLast();
		assertThat(tool.toolCallId()).isEqualTo("call-1");
		assertThat(tool.tool()).isNotNull();
		assertThat(tool.tool().args()).isEqualTo("{\"a\":1}");
		assertThat(tool.tool().result()).isEqualTo("已创建 3 项");
		assertThat(tool.tool().preflight()).containsKey("target");
		assertThat(tool.tool().status()).isEqualTo("EXECUTED");
		assertThat(tool.tool().outcome()).isEqualTo("ok");
	}

	@Test
	void keepsPendingOrderAndDecisionMetadata() {
		UiRunProjector projector = new UiRunProjector("run-2");
		projector.recordFrame(frame("start", Map.of("sessionId", "session-2")), 1L);
		PendingToolCall first = pending("call-a", "create_task", PendingToolCall.KIND_CONFIRM);
		PendingToolCall second = pending("call-b", "start_export", PendingToolCall.KIND_CONFIRM);
		second.setExpiresAt(5000L);
		second.setIrreversible(true);
		second.setReq(true);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-2", "toolCalls",
				List.of(first.asMap(), second.asMap()))), 2L);

		first.setStatus(PendingToolCall.APPROVED);
		first.setResolvedAtMs(1234L);
		projector.recordPending(first);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);

		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.as("pending 顺序 = 挂起公告顺序").containsExactly("call-a", "call-b");
		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::batchIndex).containsExactly(0, 1);
		UiRunSnapshot.Pending decided = snapshot.pending().getFirst();
		assertThat(decided.decision()).isEqualTo("approved");
		assertThat(decided.decidedAt()).isEqualTo(1234L);
		assertThat(decided.status()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(decided.name()).isEqualTo("create_task");
		assertThat(decided.kind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
		assertThat(decided.args()).as("pending 自包含参数").isEqualTo("{\"a\":1}");
		UiRunSnapshot.Pending requestOnly = snapshot.pending().get(1);
		assertThat(requestOnly.req()).isTrue();
		assertThat(requestOnly.expiresAt()).isEqualTo(5000L);
		assertThat(requestOnly.irreversible()).isTrue();
	}

	@Test
	void formSubmittedValuesStaySeparateFromDraft() throws Exception {
		UiRunProjector projector = new UiRunProjector("run-3");
		projector.recordFrame(frame("start", Map.of("sessionId", "session-3")), 1L);
		PendingToolCall submitted = pending("form-1", "generative_form", PendingToolCall.KIND_FRONTEND);
		submitted.setStatus(PendingToolCall.FRONTEND_RESULT);
		submitted.setOutcome("ok");
		submitted.setResultText("{\"name\":\"张三\"}");
		submitted.setResolvedAtMs(2000L);
		projector.recordPending(submitted);
		PendingToolCall cancelled = pending("form-2", "generative_form", PendingToolCall.KIND_FRONTEND);
		cancelled.setStatus(PendingToolCall.FRONTEND_CANCELLED);
		cancelled.setResultText("{\"name\":\"残留\"}");
		projector.recordPending(cancelled);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);

		assertThat(snapshot.pending().getFirst().submittedValues())
			.as("成功提交的表单：权威提交值 = 结果原文（整段 JSON 对象文档）")
			.isEqualTo("{\"name\":\"张三\"}");
		assertThat(snapshot.pending().get(1).submittedValues())
			.as("取消的表单保留展示草稿，但绝不写入 submittedValues")
			.isNull();
		String json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
		assertThat(json).as("快照没有草稿面（草稿只在浏览器 sessionStorage）").doesNotContain("draft");
	}

	@Test
	void confirmApprovedExecutedConvergesFromResultFrame() {
		UiRunProjector projector = new UiRunProjector("run-5");
		PendingToolCall approved = pending("call-exec", "create_task", PendingToolCall.KIND_CONFIRM);
		approved.setStatus(PendingToolCall.APPROVED);
		projector.recordPending(approved);
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-exec", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-exec", "status", "APPROVED",
				"executed", true, "outcome", "ok", "result", "已创建")), 2L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);

		UiRunSnapshot.Pending pending = snapshot.pending().getFirst();
		assertThat(pending.status()).as("已批准且已执行不得停在 APPROVED").isEqualTo(PendingToolCall.EXECUTED);
		assertThat(pending.outcome()).isEqualTo("ok");
		assertThat(pending.executed()).isTrue();
		assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.EXECUTED);
	}

	@Test
	void snapshotMarksTerminalStatusAndSerializesLongsAsStrings() throws Exception {
		UiRunProjector projector = new UiRunProjector("run-4");
		projector.recordFrame(frame("start", Map.of("sessionId", "session-4")), 1L);
		projector.recordFrame(frame("delta", Map.of("text", "正文")), 2L);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-4", "toolCalls", List.of())), 4L);
		assertThat(projector.status()).isEqualTo(RunSnapshot.SUSPENDED);
		projector.recordFrame(frame("done", Map.of("runId", "run-4", "cancelled", true,
				"model", "deepseek-flash", "usage", Map.of("output", 3))), 9L);

		UiRunSnapshot snapshot = projector.snapshot(7L, 1L, 101L);

		assertThat(snapshot.coveredSeq()).as("包含式末帧序号").isEqualTo(9L);
		assertThat(snapshot.snapshotVersion()).isEqualTo(4L);
		assertThat(snapshot.status()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(snapshot.terminal().type()).isEqualTo("done");
		assertThat(snapshot.terminal().cancelled()).isTrue();
		assertThat(snapshot.terminal().model()).isEqualTo("deepseek-flash");
		assertThat(snapshot.terminal().usage()).containsEntry("output", 3);
		var json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
			.readTree(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		assertThat(json.get("runEpoch").isTextual()).as("runEpoch 是十进制字符串").isTrue();
		assertThat(json.get("runEpoch").asText()).isEqualTo("7");
		assertThat(json.get("tenantId").asText()).isEqualTo("1");
		assertThat(json.get("coveredSeq").asText()).isEqualTo("9");
		assertThat(json.get("snapshotVersion").asText()).isEqualTo("4");
		assertThat(json.get("materializedAtMs").isTextual()).isTrue();
		assertThat(json.get("parts").get(0).get("seq").asText()).isEqualTo("2");
		assertThat(json.get("terminal").get("type").asText()).isEqualTo("done");
		assertThat(json.get("terminal").get("usage").get("output").isNumber())
			.as("usage 由 AiJsonUtils 统一序列化，Long 保持数字").isTrue();
	}

	@Test
	void toolStartProjectsOnlyAfterSuccessfulArchive() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));

			emitter.toolStart(pending("call-ok", "create_task", PendingToolCall.KIND_CONFIRM));

			UiRunSnapshot snapshot = emitter.uiSnapshot();
			assertThat(snapshot.coveredSeq()).as("归档成功才投影").isEqualTo(1L);
			assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::toolCallId).containsExactly("call-ok");
			assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId).containsExactly("call-ok");
			assertThat(snapshot.tenantId()).isEqualTo(1L);
		}
	}

	@Test
	void toolStartLeavesProjectionUntouchedWhenArchiveFails() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(failingFrames());

			emitter.toolStart(pending("call-fail", "create_task", PendingToolCall.KIND_CONFIRM));

			UiRunSnapshot snapshot = emitter.uiSnapshot();
			assertThat(snapshot.coveredSeq()).isZero();
			assertThat(snapshot.parts()).as("归档失败不得留下未入档的段").isEmpty();
			assertThat(snapshot.pending()).as("归档失败不得留下未入档的待决条目").isEmpty();
		}
	}

	@Test
	void suspendedLeavesProjectionUntouchedWhenArchiveFails() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(failingFrames());

			emitter.suspended(List.of(pending("call-suspend", "create_task", PendingToolCall.KIND_CONFIRM)),
					"state", "pending", "inst");

			UiRunSnapshot snapshot = emitter.uiSnapshot();
			assertThat(snapshot.coveredSeq()).isZero();
			assertThat(snapshot.parts()).isEmpty();
			assertThat(snapshot.pending()).isEmpty();
		}
	}

	/**
	 * 真实并发：多线程出帧与快照读取同时进行，投影结构不得损坏、覆盖序号单调、条目数不丢。
	 */
	@Test
	void concurrentEmitsAndSnapshotsStayConsistent() throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			int writers = 4;
			int perWriter = 40;
			CountDownLatch start = new CountDownLatch(1);
			AtomicReference<Throwable> failure = new AtomicReference<>();
			List<Thread> threads = new ArrayList<>();
			for (int w = 0; w < writers; w++) {
				int writer = w;
				Thread thread = new Thread(() -> {
					try {
						start.await(5, TimeUnit.SECONDS);
						for (int i = 0; i < perWriter; i++) {
							emitter.toolStart(pending("call-" + writer + "-" + i, "create_task",
									PendingToolCall.KIND_CONFIRM));
						}
					} catch (Throwable ex) {
						failure.compareAndSet(null, ex);
					}
				});
				threads.add(thread);
				thread.start();
			}
			AtomicBoolean reading = new AtomicBoolean(true);
			Thread reader = new Thread(() -> {
				try {
					start.await(5, TimeUnit.SECONDS);
					long last = 0L;
					while (reading.get()) {
						UiRunSnapshot snapshot = emitter.uiSnapshot();
						if (snapshot.coveredSeq() < last) {
							throw new IllegalStateException("coveredSeq regressed");
						}
						last = snapshot.coveredSeq();
					}
				} catch (Throwable ex) {
					failure.compareAndSet(null, ex);
				}
			});
			reader.start();
			start.countDown();
			for (Thread thread : threads) {
				thread.join(10000);
			}
			reading.set(false);
			reader.join(10000);

			assertThat(failure.get()).as("并发出帧 + 快照不得抛结构异常").isNull();
			UiRunSnapshot snapshot = emitter.uiSnapshot();
			assertThat(snapshot.coveredSeq()).isEqualTo((long) writers * perWriter);
			assertThat(snapshot.pending()).hasSize(writers * perWriter);
		}
	}

	private static FrameStore failingFrames() {
		FrameStore frames = mock(FrameStore.class);
		when(frames.appendAndAllocateSeq(anyString(), anyMap(), any(), anyLong()))
			.thenReturn(FrameStore.AppendResult.skipped());
		return frames;
	}

	private static SseChatEmitter emitter(FrameStore frames) {
		return new SseChatEmitter(RUN_ID, new InMemoryRunStore(), frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				SseWriteBudget.direct(), new FakeWakeBus(new ArrayList<>()), null, null);
	}

	@Test
	void recordFrameCreatesMinimalPendingForToolStart() {
		UiRunProjector projector = new UiRunProjector("run-rebuild");
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-min", "name", "create_task",
				"kind", "CONFIRM", "args", "{\"a\":1}")), 1L);

		UiRunSnapshot.Pending pending = projector.snapshot(0L, 1L, 101L).pending().getFirst();
		assertThat(pending.toolCallId()).isEqualTo("call-min");
		assertThat(pending.name()).isEqualTo("create_task");
		assertThat(pending.kind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
		assertThat(pending.args()).isEqualTo("{\"a\":1}");
		assertThat(pending.status()).as("最小待决态").isEqualTo(PendingToolCall.PENDING);
		assertThat(pending.decision()).as("决策只由 confirm_decision 补齐").isNull();
		assertThat(pending.executed()).isFalse();
	}

	@Test
	void lateStalePendingDoesNotRegressDecisionOrStatus() {
		UiRunProjector projector = new UiRunProjector("run-stale");
		PendingToolCall approved = pending("call-stale", "create_task", PendingToolCall.KIND_CONFIRM);
		approved.setStatus(PendingToolCall.APPROVED);
		approved.setResolvedAtMs(1234L);
		projector.recordPending(approved);

		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-stale", "name", "create_task",
				"args", "{\"a\":1}")), 1L);
		PendingToolCall stale = pending("call-stale", "create_task", PendingToolCall.KIND_CONFIRM);
		stale.setStatus(PendingToolCall.PENDING);
		projector.recordPending(stale);

		UiRunSnapshot.Pending pending = projector.snapshot(0L, 1L, 101L).pending().getFirst();
		assertThat(pending.decision()).isEqualTo("approved");
		assertThat(pending.decidedAt()).isEqualTo(1234L);
		assertThat(pending.status()).as("旧 PENDING 不得把已批准回退").isEqualTo(PendingToolCall.APPROVED);
		assertThat(pending.args()).isEqualTo("{\"a\":1}");
	}

	@Test
	void unknownOutcomeDoesNotMarkPendingExecuted() {
		assertOutcomeDoesNotUplift(ToolOutcome.UNKNOWN);
	}

	@Test
	void blockedOutcomeDoesNotMarkPendingExecuted() {
		assertOutcomeDoesNotUplift(ToolOutcome.BLOCKED);
	}

	@Test
	void skippedOutcomeDoesNotMarkPendingExecuted() {
		assertOutcomeDoesNotUplift(ToolOutcome.SKIPPED);
	}

	private static void assertOutcomeDoesNotUplift(ToolOutcome outcome) {
		UiRunProjector projector = new UiRunProjector("run-non-ok");
		PendingToolCall pending = pending("call-non-ok", "create_task", PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		projector.recordPending(pending);
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-non-ok", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-non-ok", "status", "APPROVED",
				"executed", false, "outcome", outcome.wire())), 2L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
		assertThat(projected.status()).as("%s 不是已执行证据", outcome).isNotEqualTo(PendingToolCall.EXECUTED);
		assertThat(projected.executed()).isFalse();
		assertThat(snapshot.parts().getLast().tool().status()).isNotEqualTo(PendingToolCall.EXECUTED);
	}

	@Test
	void toolResultLiftsExecutedWhenPendingObjectLagsBehind() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			PendingToolCall pending = pending("call-lag", "create_task", PendingToolCall.KIND_CONFIRM);
			pending.setStatus(PendingToolCall.APPROVED);
			pending.setOutcome("ok");
			pending.setExecuted(false);

			emitter.toolStart(pending);
			emitter.toolResult(pending, false, "已创建");

			UiRunSnapshot snapshot = emitter.uiSnapshot();
			UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
			assertThat(projected.status()).as("结果帧 ok 已提升 EXECUTED，滞后条目不得重置")
				.isEqualTo(PendingToolCall.EXECUTED);
			assertThat(projected.executed()).isTrue();
			assertThat(projected.outcome()).isEqualTo("ok");
			assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.EXECUTED);
		}
	}

	@Test
	void authorizationReadRunsOutsideEmitLock() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			AtomicReference<Object> lockRef = new AtomicReference<>();
			AtomicBoolean authorityRead = new AtomicBoolean();
			AtomicBoolean lockedDuringAuthorityRead = new AtomicBoolean(true);
			InMemoryRunStore store = new InMemoryRunStore() {
				@Override
				public LeaseService.LeaseAuthority runLeaseAuthority(String runId) {
					authorityRead.set(true);
					Object lock = lockRef.get();
					lockedDuringAuthorityRead.set(lock != null && Thread.holdsLock(lock));
					return super.runLeaseAuthority(runId);
				}
			};
			SseChatEmitter emitter = new SseChatEmitter(RUN_ID, store, new InMemoryFrameStore(new ArrayList<>()),
					Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
					AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(),
					new FakeWakeBus(new ArrayList<>()), null, null);
			lockRef.set(ReflectionTestUtils.getField(emitter, "emitLock"));

			emitter.toolStart(pending("call-auth", "create_task", PendingToolCall.KIND_CONFIRM));

			assertThat(authorityRead).isTrue();
			assertThat(lockedDuringAuthorityRead).as("租约授权预检必须在 emitLock 之外").isFalse();
		}
	}

	@Test
	void suspendedFrameProjectsToolStatusBeforeResult() {
		UiRunProjector projector = new UiRunProjector("run-susp");
		PendingToolCall pending = pending("call-susp", "create_task", PendingToolCall.KIND_CONFIRM);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-susp",
				"toolCalls", List.of(pending.asMap()))), 1L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.pending().getFirst().status()).isEqualTo(PendingToolCall.PENDING);
		assertThat(snapshot.parts().getFirst().tool().status())
			.as("结果前 Tool.status 必须与 Pending 同源").isEqualTo(PendingToolCall.PENDING);
	}

	@Test
	void confirmDecisionProjectsToolStatusApproved() {
		UiRunProjector projector = new UiRunProjector("run-confirm");
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-confirm", "name", "create_task")), 1L);
		projector.recordFrame(frame("confirm_request", Map.of("toolCallId", "call-confirm", "name", "create_task",
				"args", "{\"a\":1}")), 2L);
		assertThat(projector.snapshot(0L, 1L, 101L).parts().getLast().tool().status())
			.as("确认请求前置态").isEqualTo(PendingToolCall.PENDING);

		projector.recordFrame(frame("confirm_decision", Map.of("toolCallId", "call-confirm",
				"decision", "approved", "status", "APPROVED")), 3L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.pending().getFirst().status()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.APPROVED);
	}

	@Test
	void lateApprovedResultDoesNotRegressExecutedToolStatus() {
		UiRunProjector projector = new UiRunProjector("run-tool-regress");
		projector.recordPending(pending("call-regress", "create_task", PendingToolCall.KIND_CONFIRM));
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-regress", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-regress", "status", "EXECUTED",
				"executed", true, "outcome", "ok", "result", "已创建")), 2L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-regress", "status", "APPROVED",
				"executed", false, "outcome", "unknown")), 3L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.parts().getLast().tool().status())
			.as("EXECUTED 不得被迟到的 APPROVED 结果帧改写").isEqualTo(PendingToolCall.EXECUTED);
		assertThat(snapshot.pending().getFirst().status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(snapshot.pending().getFirst().outcome()).isEqualTo("ok");
	}

	@Test
	void firstTerminalStatusWinsOverLaterTerminalFrame() {
		UiRunProjector projector = new UiRunProjector("run-terminal-first");
		projector.recordPending(pending("call-term", "create_task", PendingToolCall.KIND_CONFIRM));
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-term", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-term", "status", "EXECUTED",
				"executed", true, "outcome", "ok")), 2L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-term", "status", "CANCELLED",
				"outcome", "cancelled")), 3L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.pending().getFirst().status())
			.as("首个终态获胜，不被后续旧帧改成另一终态").isEqualTo(PendingToolCall.EXECUTED);
		assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(snapshot.pending().getFirst().outcome()).isEqualTo("ok");
	}

	@Test
	void pendingToCancelledStillApplies() {
		UiRunProjector projector = new UiRunProjector("run-cancel-ok");
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-cancel", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-cancel", "status", "CANCELLED",
				"outcome", "cancelled")), 2L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.pending().getFirst().status()).isEqualTo(PendingToolCall.CANCELLED);
		assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.CANCELLED);
	}

	@Test
	void successfulResultClearsStaleErrorCode() {
		UiRunProjector projector = new UiRunProjector("run-code");
		PendingToolCall pending = pending("call-code", "create_task", PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setCode("OLD_FAILURE");
		projector.recordPending(pending);
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-code", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-code", "status", "EXECUTED",
				"executed", true, "outcome", "ok")), 2L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		assertThat(snapshot.pending().getFirst().code()).as("成功结果清除旧错误码").isNull();
		assertThat(snapshot.parts().getLast().tool().code()).isNull();
	}

	@Test
	void frontendToolRequestProjectsExpiresAt() {
		UiRunProjector projector = new UiRunProjector("run-expire");
		projector.recordFrame(frame("frontend_tool_request", Map.of("toolCallId", "form-ex", "name", "start_export",
				"expiresAt", 5000L)), 1L);

		UiRunSnapshot.Pending pending = projector.snapshot(0L, 1L, 101L).pending().getFirst();
		assertThat(pending.expiresAt()).isEqualTo(5000L);
		assertThat(pending.status()).isEqualTo(PendingToolCall.PENDING);
	}

	@Test
	void projectionFailureStillRunsWakeAndPropagates() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			FakeWakeBus bus = new FakeWakeBus(new ArrayList<>());
			SseChatEmitter emitter = new SseChatEmitter(RUN_ID, new InMemoryRunStore(),
					new InMemoryFrameStore(new ArrayList<>()), Runnable::run,
					AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
					AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), bus, null, null);
			Map<String, Object> frame = frame("context", Map.of());

			assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(emitter, "isFrameArchivedInternal", frame,
					(java.util.function.Consumer<UiRunProjector>) projector -> {
						throw new IllegalStateException("projection boom");
					}))
				.as("投影异常必须真实上抛").hasMessageContaining("projection boom");
			assertThat(bus.published).as("异常不得跳过锁外唤醒发布").isNotEmpty();
		}
	}

	/**
	 * 真实 emitter 的 recordFrame → recordPending 顺序：成功结果清空旧 code 后，
	 * 随后到达的滞后条目不得用 canonical 旧 code/unknown 结局把已终结投影写回。
	 */
	@Test
	void realEmitterResultKeepsStalePendingCodeCleared() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			PendingToolCall approved = pending("call-emit-code", "create_task", PendingToolCall.KIND_CONFIRM);
			approved.setStatus(PendingToolCall.APPROVED);
			approved.setCode("OLD_FAILURE");
			emitter.toolStart(approved);

			PendingToolCall success = pending("call-emit-code", "create_task", PendingToolCall.KIND_CONFIRM);
			success.setStatus(PendingToolCall.EXECUTED);
			success.setOutcome("ok");
			success.setExecuted(true);
			emitter.toolResult(success, false, "已创建");

			PendingToolCall lagging = pending("call-emit-code", "create_task", PendingToolCall.KIND_CONFIRM);
			lagging.setStatus(PendingToolCall.APPROVED);
			lagging.setCode("OLD_FAILURE");
			emitter.toolStart(lagging);

			UiRunSnapshot snapshot = emitter.uiSnapshot();
			UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
			assertThat(projected.code()).as("滞后条目不得写回旧 code").isNull();
			assertThat(projected.outcome()).as("滞后条目的 unknown 结局不得覆盖 ok").isEqualTo("ok");
			assertThat(projected.status()).isEqualTo(PendingToolCall.EXECUTED);
			assertThat(snapshot.parts().getLast().tool().code()).isNull();
			assertThat(projected.result()).as("结果帧必须同步写入 Pending.result")
				.isNotNull()
				.isEqualTo(snapshot.parts().getLast().tool().result());
		}
	}

	/**
	 * 首个终态锁定整次调用的结果事实：迟到冲突帧的状态/结果/结局/码/执行者一律不生效。
	 */
	@Test
	void firstTerminalLocksResultFactsAgainstLateConflictFrame() {
		UiRunProjector projector = new UiRunProjector("run-terminal-facts");
		projector.recordPending(pending("call-facts", "create_task", PendingToolCall.KIND_CONFIRM));
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-facts", "name", "create_task")), 1L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-facts", "status", "EXECUTED",
				"executed", true, "outcome", "ok", "result", "已创建", "executedBy", "worker-a")), 2L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-facts", "outcome", "error",
				"result", "迟到的冲突结果", "code", "LATE_FAILURE", "executedBy", "worker-b")), 3L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
		assertThat(projected.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(projected.outcome()).as("首个终态结局不得被迟到帧改写").isEqualTo("ok");
		assertThat(projected.code()).isNull();
		assertThat(projected.executedBy()).isEqualTo("worker-a");
		assertThat(projected.result()).as("首个终态结果帧必须同步写入 Pending.result").isEqualTo("已创建");
		UiRunSnapshot.Tool tool = snapshot.parts().getLast().tool();
		assertThat(tool.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(tool.result()).as("首个终态结果不得被迟到帧改写").isEqualTo("已创建");
		assertThat(projected.result()).as("Pending.result 与 Tool.result 同源").isEqualTo(tool.result());
		assertThat(tool.outcome()).isEqualTo("ok");
		assertThat(tool.code()).isNull();
	}

	/**
	 * 终态后迟到的 {@code confirm_decision} 不得回退权威回执：Pending 与 Tool 的状态、决策、
	 * 决策时刻、结局与结果原文保持首次终态事实，只有覆盖序号继续推进。
	 */
	@Test
	void lateConfirmDecisionDoesNotRegressTerminalReceipt() {
		UiRunProjector projector = new UiRunProjector("run-late-confirm");
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-late-confirm",
				"name", "create_task", "kind", PendingToolCall.KIND_CONFIRM)), 1L);
		projector.recordFrame(frame("confirm_decision", Map.of("toolCallId", "call-late-confirm",
				"decision", "approved", "status", PendingToolCall.APPROVED, "atMs", 2000L)), 2L);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-late-confirm",
				"status", PendingToolCall.EXECUTED, "outcome", "ok", "result", "已创建")), 3L);
		projector.recordFrame(frame("confirm_decision", Map.of("toolCallId", "call-late-confirm",
				"decision", "rejected", "status", PendingToolCall.REJECTED, "atMs", 4000L)), 4L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
		UiRunSnapshot.Tool tool = snapshot.parts().getLast().tool();
		assertThat(projected.decision()).as("终态后迟到拒绝不得改写决策").isEqualTo("approved");
		assertThat(projected.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(projected.decidedAt()).isEqualTo(2000L);
		assertThat(projected.outcome()).isEqualTo("ok");
		assertThat(projected.result()).isEqualTo("已创建");
		assertThat(tool.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(tool.outcome()).isEqualTo("ok");
		assertThat(tool.result()).isEqualTo("已创建");
		assertThat(snapshot.coveredSeq()).as("迟到帧仍可推进覆盖序号").isEqualTo(4L);
	}

	/**
	 * 非终态的首次拒绝必须正常落到回执：终态守卫不得把 PENDING → REJECTED 卡死。
	 */
	@Test
	void pendingConfirmationRejectsBeforeTerminal() {
		UiRunProjector projector = new UiRunProjector("run-first-reject");
		projector.recordFrame(frame("tool_start", Map.of("toolCallId", "call-first-reject",
				"name", "create_task", "kind", PendingToolCall.KIND_CONFIRM)), 1L);
		projector.recordFrame(frame("confirm_decision", Map.of("toolCallId", "call-first-reject",
				"decision", "rejected", "status", PendingToolCall.REJECTED, "atMs", 2000L)), 2L);

		UiRunSnapshot snapshot = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = snapshot.pending().getFirst();
		assertThat(projected.decision()).isEqualTo("rejected");
		assertThat(projected.status()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(projected.decidedAt()).isEqualTo(2000L);
		assertThat(snapshot.parts().getLast().tool().status()).isEqualTo(PendingToolCall.REJECTED);
	}

	/**
	 * suspended 重放是单调合并：0/缺失的认领序号不得清除既有认领事实，更大值正常推进。
	 */
	@Test
	void staleSuspendedFrameDoesNotClearClaimEvidence() {
		UiRunProjector projector = new UiRunProjector("run-claim");
		Map<String, Object> claimed = new LinkedHashMap<>();
		claimed.put("toolCallId", "call-claim");
		claimed.put("name", "create_task");
		claimed.put("kind", PendingToolCall.KIND_CONFIRM);
		claimed.put("status", PendingToolCall.PENDING);
		claimed.put("claimedAtMs", 111L);
		claimed.put("claimedEpoch", 222L);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-claim",
				"toolCalls", List.of(claimed))), 1L);

		Map<String, Object> stale = new LinkedHashMap<>();
		stale.put("toolCallId", "call-claim");
		stale.put("status", PendingToolCall.PENDING);
		stale.put("claimedAtMs", 0L);
		stale.put("claimedEpoch", 0L);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-claim",
				"toolCalls", List.of(stale))), 2L);

		UiRunSnapshot afterStale = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending held = afterStale.pending().getFirst();
		assertThat(held.claimedAtMs()).as("零值不得清除认领时刻").isEqualTo(111L);
		assertThat(held.claimedEpoch()).as("零值不得清除认领代次").isEqualTo(222L);
		assertThat(held.status()).isEqualTo(PendingToolCall.PENDING);
		assertThat(afterStale.parts().getLast().tool().status()).isEqualTo(PendingToolCall.PENDING);

		Map<String, Object> advanced = new LinkedHashMap<>();
		advanced.put("toolCallId", "call-claim");
		advanced.put("status", PendingToolCall.PENDING);
		advanced.put("claimedAtMs", 333L);
		advanced.put("claimedEpoch", 444L);
		projector.recordFrame(frame("suspended", Map.of("runId", "run-claim",
				"toolCalls", List.of(advanced))), 3L);

		UiRunSnapshot.Pending advancedState = projector.snapshot(0L, 1L, 101L).pending().getFirst();
		assertThat(advancedState.claimedAtMs()).as("更大认领时刻正常推进").isEqualTo(333L);
		assertThat(advancedState.claimedEpoch()).as("更大认领代次正常推进").isEqualTo(444L);
	}

	/**
	 * 真实 emitter 的 recordFrame → recordPending 顺序：滞后条目携带更早期限不得缩短已投影的到期时刻。
	 */
	@Test
	void stalePendingDoesNotShortenProjectedExpiresAt() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			PendingToolCall pending = pending("call-exp-hold", "start_export", PendingToolCall.KIND_FRONTEND);
			pending.setExpiresAt(9000L);
			emitter.frontendToolRequest(pending, null);

			pending.setExpiresAt(3000L);
			emitter.suspended(List.of(pending), "state", "pending", "inst");

			assertThat(emitter.uiSnapshot().pending().getFirst().expiresAt())
				.as("旧条目携带更早期限不得缩短投影").isEqualTo(9000L);
		}
	}

	/**
	 * 真实 emitter：重新下发带更大期限的请求帧可延长投影到期时刻。
	 */
	@Test
	void reissueExtendsProjectedExpiresAt() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			PendingToolCall pending = pending("call-exp-grow", "start_export", PendingToolCall.KIND_FRONTEND);
			pending.setExpiresAt(5000L);
			emitter.frontendToolRequest(pending, null);

			emitter.frontendToolRequest(pending, 30);

			assertThat(emitter.uiSnapshot().pending().getFirst().expiresAt())
				.as("重新下发可延长到期时刻").isGreaterThan(5000L);
		}
	}

	/**
	 * 真实 emitter：终态后到期时刻冻结，迟到/重复下发带更大期限不得再延长。
	 */
	@Test
	void terminalPendingKeepsExpiresAtAgainstLaterExtension() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SseChatEmitter emitter = emitter(new InMemoryFrameStore(new ArrayList<>()));
			PendingToolCall pending = pending("call-exp-frozen", "start_export", PendingToolCall.KIND_FRONTEND);
			pending.setExpiresAt(5000L);
			emitter.frontendToolRequest(pending, null);

			pending.setStatus(PendingToolCall.FRONTEND_CANCELLED);
			pending.setOutcome("cancelled");
			emitter.frontendToolResult(pending, null);

			emitter.frontendToolRequest(pending, 30);

			assertThat(emitter.uiSnapshot().pending().getFirst().expiresAt())
				.as("终态后不得再延长到期时刻").isEqualTo(5000L);
		}
	}

	/**
	 * hydrate 必须以权威快照为底恢复完整 parts/pending/结果/回执/版本/覆盖序号/终态，
	 * 不允许留下"只有段、没有回执"的半投影。
	 */
	@Test
	void hydrateRestoresPartsPendingResultReceiptAndTerminal() {
		UiRunSnapshot.Tool tool = new UiRunSnapshot.Tool("create_task", PendingToolCall.KIND_CONFIRM,
				"{\"a\":1}", "已创建 3 项", true, Map.of("target", Map.of("title", "任务")),
				PendingToolCall.EXECUTED, "ok", null);
		List<UiRunSnapshot.Part> parts = List.of(
				new UiRunSnapshot.Part("text", "已有正文", null, 2L, 1000L, 1500L, 1500L, true, "entry-1", null),
				new UiRunSnapshot.Part("tool", null, "call-h", 5L, 1600L, null, 1700L, false, null, tool));
		UiRunSnapshot.Pending pending = new UiRunSnapshot.Pending(0, "call-h", "create_task",
				PendingToolCall.KIND_CONFIRM, "{\"a\":1}", PendingToolCall.EXECUTED, true, "approved",
				2000L, null, "ok", null, "已创建 3 项", Map.of("target", Map.of("title", "任务")),
				true, "worker-a", 111L, 222L, 5000L, true, false, null);
		UiRunSnapshot.Terminal terminal = new UiRunSnapshot.Terminal("done", false, null, null,
				"deepseek-flash", Map.of("output", 3));
		UiRunSnapshot snapshot = new UiRunSnapshot("run-hydrate", "session-h", 1L, 101L, 3L, 7L, 42L,
				RunSnapshot.DONE, parts, List.of(pending), terminal, 9000L);

		UiRunProjector projector = new UiRunProjector("run-hydrate");
		projector.hydrate(snapshot);

		UiRunSnapshot rebuilt = projector.snapshot(3L, 1L, 101L);
		assertThat(rebuilt.coveredSeq()).isEqualTo(42L);
		assertThat(rebuilt.snapshotVersion()).isEqualTo(7L);
		assertThat(rebuilt.sessionId()).isEqualTo("session-h");
		assertThat(rebuilt.status()).isEqualTo(RunSnapshot.DONE);
		assertThat(rebuilt.terminal()).isEqualTo(terminal);
		assertThat(rebuilt.parts()).hasSize(2);
		assertThat(rebuilt.parts().getFirst().text()).isEqualTo("已有正文");
		assertThat(rebuilt.parts().getFirst().messageBoundary()).isTrue();
		assertThat(rebuilt.parts().getFirst().entryId()).isEqualTo("entry-1");
		assertThat(rebuilt.parts().getLast().tool()).isEqualTo(tool);
		UiRunSnapshot.Pending rebuiltPending = rebuilt.pending().getFirst();
		assertThat(rebuiltPending.decision()).isEqualTo("approved");
		assertThat(rebuiltPending.decidedAt()).isEqualTo(2000L);
		assertThat(rebuiltPending.status()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(rebuiltPending.result()).isEqualTo("已创建 3 项");
		assertThat(rebuiltPending.claimedAtMs()).isEqualTo(111L);
		assertThat(rebuiltPending.claimedEpoch()).isEqualTo(222L);
		assertThat(rebuiltPending.expiresAt()).isEqualTo(5000L);
	}

	/**
	 * 结果帧先于待决条目到达（Task 1 deferred）：hydrate 后重放结果帧，再由权威条目建立 pending 时，
	 * Pending 的 result/outcome/status 必须与 Tool 同源，不得留下"Tool 有结果、Pending 空"。
	 */
	@Test
	void hydrateThenResultFirstTailKeepsPendingAndToolSameSource() {
		UiRunSnapshot.Tool tool = new UiRunSnapshot.Tool("create_task", PendingToolCall.KIND_CONFIRM,
				"{\"a\":1}", null, false, null, PendingToolCall.PENDING, null, null);
		UiRunSnapshot.Part toolPart = new UiRunSnapshot.Part("tool", null, "call-tail", 1L, 1000L, null,
				1000L, false, null, tool);
		UiRunSnapshot base = new UiRunSnapshot("run-tail", "session-tail", 1L, 101L, 0L, 1L, 1L,
				RunSnapshot.RUNNING, List.of(toolPart), List.of(), null, 1000L);

		UiRunProjector projector = new UiRunProjector("run-tail");
		projector.hydrate(base);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-tail", "executed", true,
				"outcome", "ok", "result", "已创建")), 2L);
		PendingToolCall lagging = pending("call-tail", "create_task", PendingToolCall.KIND_CONFIRM);
		lagging.setStatus(PendingToolCall.APPROVED);
		lagging.setCode("OLD_FAILURE");
		projector.recordPending(lagging);

		UiRunSnapshot rebuilt = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = rebuilt.pending().getFirst();
		UiRunSnapshot.Tool rebuiltTool = rebuilt.parts().getLast().tool();
		assertThat(projected.result()).as("Pending.result 必须从权威 Tool 补齐").isEqualTo("已创建")
			.isEqualTo(rebuiltTool.result());
		assertThat(projected.outcome()).isEqualTo("ok").isEqualTo(rebuiltTool.outcome());
		assertThat(projected.code()).as("Tool 首个终态的 null 必须清掉滞后旧码").isNull();
		assertThat(rebuiltTool.code()).isNull();
		assertThat(projected.status()).isEqualTo(PendingToolCall.EXECUTED)
			.isEqualTo(rebuiltTool.status());
		assertThat(projected.executed()).isTrue();
		assertThat(rebuilt.coveredSeq()).isEqualTo(2L);
	}

	/**
	 * B3 反例：结果帧先到即锁定终态；滞后 canonical 携带冲突 outcome/code/result 时整体无效。
	 */
	@Test
	void resultFirstTerminalWinsOverConflictingLaggingCanonical() {
		UiRunSnapshot.Tool tool = new UiRunSnapshot.Tool("create_task", PendingToolCall.KIND_CONFIRM,
				"{\"a\":1}", null, false, null, PendingToolCall.PENDING, null, null);
		UiRunSnapshot.Part toolPart = new UiRunSnapshot.Part("tool", null, "call-conflict", 1L, 1000L, null,
				1000L, false, null, tool);
		UiRunSnapshot base = new UiRunSnapshot("run-conflict", "session-conflict", 1L, 101L, 0L, 1L, 1L,
				RunSnapshot.RUNNING, List.of(toolPart), List.of(), null, 1000L);

		UiRunProjector projector = new UiRunProjector("run-conflict");
		projector.hydrate(base);
		projector.recordFrame(frame("tool_result", Map.of("toolCallId", "call-conflict", "executed", true,
				"outcome", "ok", "result", "已创建")), 2L);
		PendingToolCall lagging = pending("call-conflict", "create_task", PendingToolCall.KIND_CONFIRM);
		lagging.setStatus(PendingToolCall.EXECUTED);
		lagging.setOutcome("failed");
		lagging.setCode("OLD_FAILURE");
		lagging.setResultText("失败结果");
		projector.recordPending(lagging);

		UiRunSnapshot rebuilt = projector.snapshot(0L, 1L, 101L);
		UiRunSnapshot.Pending projected = rebuilt.pending().getFirst();
		UiRunSnapshot.Tool rebuiltTool = rebuilt.parts().getLast().tool();
		assertThat(projected.status()).as("结果帧的终态获胜").isEqualTo(PendingToolCall.EXECUTED)
			.isEqualTo(rebuiltTool.status());
		assertThat(projected.outcome()).isEqualTo("ok").isEqualTo(rebuiltTool.outcome());
		assertThat(projected.result()).isEqualTo("已创建").isEqualTo(rebuiltTool.result());
		assertThat(projected.code()).isNull();
		assertThat(rebuiltTool.code()).isNull();
	}

	private static PendingToolCall pending(String toolCallId, String name, String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setKind(kind);
		pending.setArguments("{\"a\":1}");
		return pending;
	}

	private static Map<String, Object> frame(String type, Map<String, Object> payload) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1000L);
		frame.putAll(payload);
		return frame;
	}

}
