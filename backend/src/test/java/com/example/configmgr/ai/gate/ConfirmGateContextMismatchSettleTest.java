package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 跨任务请求的结算入口：复用既有单写者/唤醒/续跑骨架，只改 pending 的精确终态字段，
 * 不发任何用户可见工具帧。
 */
class ConfirmGateContextMismatchSettleTest {

	private static final String RUN_ID = "run-context-mismatch";

	private static final String SESSION_ID = "s-context-mismatch";

	private static final String CALL_ID = "call-context-mismatch";

	private static final long ORIGINAL_TASK_ID = 42L;

	private static final long CURRENT_TASK_ID = 7L;

	private final RequestContextUtils.SafeCloseable identityScope = RequestContextUtils.useContext(1L, 101L);

	private final CountingStore store = new CountingStore();

	private final AiProperties properties = new AiProperties();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.properties);

	private final SseChatEmitter out = this.registry.of(RUN_ID);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
		this.beacon, List.of());

	@BeforeEach
	void seedSuspendedRunWithPending() {
		this.store.setDeepCopyPending(true);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", ORIGINAL_TASK_ID, "ACTIVE",
			Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"), "selectionSynced", true)).toMap());
		this.store.save(snapshot);
		this.store.putPending(RUN_ID, pending(PendingToolCall.KIND_CONFIRM));
	}

	@AfterEach
	void closeIdentityScope() {
		this.identityScope.close();
	}

	@Test
	void confirmEntryIsSettledAsNotExecutedWithExactInvariantsAndNoUserFrames() {
		FrameWire wire = FrameWire.attachTo(this.out);
		PendingToolCall before = this.store.pendingRaw(RUN_ID, CALL_ID);

		ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_CONFIRM, ORIGINAL_TASK_ID, CURRENT_TASK_ID);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(submission.woke()).isFalse();
		assertThat(submission.resumeTrigger().triggered()).isFalse();
		assertThat(submission.resumeTrigger().outcome()).isEqualTo("NO_RESUME_SERVICE");
		assertThat(this.store.tryApplyDecisionCalls).isEqualTo(1);

		PendingToolCall settled = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(settled.getOutcome()).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(settled.getCode()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getReason()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getResultText())
			.isEqualTo(expectedResultText("任务 #7", "任务 #42"))
			.doesNotContain("返回原任务", "原任务未", "后再操作");
		assertThat(settled.isTranscriptSegmentRequired()).isFalse();
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getExecutedBy()).isNull();
		assertThat(settled.getResolvedAtMs()).isPositive();

		assertThat(settled.getToolCallId()).isEqualTo(before.getToolCallId());
		assertThat(settled.getName()).isEqualTo(before.getName());
		assertThat(settled.getType()).isEqualTo(before.getType());
		assertThat(settled.getKind()).isEqualTo(before.getKind());
		assertThat(settled.getArguments()).isEqualTo(before.getArguments());
		assertThat(settled.getPreflight()).isEqualTo(before.getPreflight());
		assertThat(settled.getDraftTaskId()).isEqualTo(before.getDraftTaskId());
		assertThat(settled.getDraftRunId()).isEqualTo(before.getDraftRunId());
		assertThat(settled.getCreatedTaskId()).isEqualTo(before.getCreatedTaskId());
		assertThat(settled.getCreatedJobId()).isEqualTo(before.getCreatedJobId());
		assertThat(settled.getReq()).isEqualTo(before.getReq());
		assertThat(settled.getReqAtMs()).isEqualTo(before.getReqAtMs());

		assertThat(wire.types()).doesNotContain("tool_start", "tool_result", "frontend_tool_result",
			"confirm_decision", "confirm_request", "frontend_tool_request");
		assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("tool_start", "tool_result",
			"frontend_tool_result", "confirm_decision", "confirm_request", "frontend_tool_request");
		assertThat(this.store.ledgerCounts(RUN_ID)).isEmpty();
	}

	@Test
	void frontendEntryIsSettledWithoutEmittingFrontendFrames() {
		this.store.putPending(RUN_ID, pending(PendingToolCall.KIND_FRONTEND));
		FrameWire wire = FrameWire.attachTo(this.out);

		ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_FRONTEND, ORIGINAL_TASK_ID, CURRENT_TASK_ID);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall settled = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(settled.getOutcome()).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(settled.getCode()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getReason()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getResultText())
			.isEqualTo(expectedResultText("任务 #7", "任务 #42"))
			.doesNotContain("返回原任务", "原任务未", "后再操作");
		assertThat(settled.isTranscriptSegmentRequired()).isFalse();
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getExecutedBy()).isNull();
		assertThat(wire.types()).doesNotContain("tool_start", "tool_result", "frontend_tool_result",
			"confirm_decision", "confirm_request", "frontend_tool_request");
	}

	@Test
	void contextMismatchResultTextIsNeutralAndExactForNullTaskBranches() {
		String nullOriginalCall = "call-null-original";
		PendingToolCall nullOriginal = pending(PendingToolCall.KIND_CONFIRM);
		nullOriginal.setToolCallId(nullOriginalCall);
		this.store.putPending(RUN_ID, nullOriginal);
		this.gate.settleContextMismatch(RUN_ID, nullOriginalCall, PendingToolCall.KIND_CONFIRM, null,
			CURRENT_TASK_ID);
		assertThat(this.store.pendingRaw(RUN_ID, nullOriginalCall).getResultText())
			.isEqualTo(expectedResultText("任务 #7", "未知任务"))
			.doesNotContain("返回原任务", "原任务未", "后再操作");

		String nullCurrentCall = "call-null-current";
		PendingToolCall nullCurrent = pending(PendingToolCall.KIND_FRONTEND);
		nullCurrent.setToolCallId(nullCurrentCall);
		this.store.putPending(RUN_ID, nullCurrent);
		this.gate.settleContextMismatch(RUN_ID, nullCurrentCall, PendingToolCall.KIND_FRONTEND, ORIGINAL_TASK_ID,
			null);
		assertThat(this.store.pendingRaw(RUN_ID, nullCurrentCall).getResultText())
			.isEqualTo(expectedResultText("未知任务", "任务 #42"))
			.doesNotContain("返回原任务", "原任务未", "后再操作");

		String bothNullCall = "call-both-null";
		PendingToolCall bothNull = pending(PendingToolCall.KIND_CONFIRM);
		bothNull.setToolCallId(bothNullCall);
		this.store.putPending(RUN_ID, bothNull);
		this.gate.settleContextMismatch(RUN_ID, bothNullCall, PendingToolCall.KIND_CONFIRM, null, null);
		assertThat(this.store.pendingRaw(RUN_ID, bothNullCall).getResultText())
			.isEqualTo(expectedResultText("未知任务", "未知任务"))
			.doesNotContain("返回原任务", "原任务未", "后再操作");
	}

	private static String expectedResultText(String current, String original) {
		return "TASK_CONTEXT_MISMATCH：本次调用未执行 —— 当前页面上下文属于" + current
			+ "，该调用挂起于" + original + "。结果已结算，无需重试，也不要调用任何工具、切换或导航任务、新建会话；本轮直接结束并向用户说明本次操作未执行。";
	}

	@Test
	void parkEnabledStillEmitsNoUserFrames() {
		AiProperties parkEnabled = new AiProperties();
		parkEnabled.getPark().setEnabled(true);
		RunRegistry parkRegistry = TestRunRegistryFactory.create(this.store, parkEnabled);
		ConfirmGate parkGate = new ConfirmGate(this.store, parkRegistry, parkEnabled, this.cancellations, this.beacon,
			List.of());
		FrameWire wire = FrameWire.attachTo(parkRegistry.of(RUN_ID));

		ConfirmGate.Submission submission = parkGate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_CONFIRM, ORIGINAL_TASK_ID, CURRENT_TASK_ID);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(wire.types()).doesNotContain("tool_start", "tool_result", "frontend_tool_result",
			"confirm_decision", "confirm_request", "frontend_tool_request");
	}

	@Test
	void duplicateSettlementIsIdempotentAndDoesNotRewriteOrRetrigger() {
		FrameWire wire = FrameWire.attachTo(this.out);
		this.gate.settleContextMismatch(RUN_ID, CALL_ID, PendingToolCall.KIND_CONFIRM,
			ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		PendingToolCall first = this.store.pendingRaw(RUN_ID, CALL_ID);

		ConfirmGate.Submission duplicate = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_CONFIRM, CURRENT_TASK_ID, 99L);

		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		assertThat(this.store.tryApplyDecisionCalls).isEqualTo(1);
		PendingToolCall after = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(after.getStatus()).isEqualTo(first.getStatus());
		assertThat(after.getResultText()).isEqualTo(first.getResultText());
		assertThat(after.getResolvedAtMs()).isEqualTo(first.getResolvedAtMs());
		assertThat(wire.types()).doesNotContain("tool_result", "frontend_tool_result", "confirm_decision");
	}

	@Test
	void missingWrongKindAndDecidedEntriesDoNotSettle() {
		ConfirmGate.Submission missing = this.gate.settleContextMismatch(RUN_ID, "missing-call",
			PendingToolCall.KIND_CONFIRM, ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		assertThat(missing.outcome()).isEqualTo(ConfirmGate.Outcome.NOT_FOUND);
		assertThat(this.store.tryApplyDecisionCalls).isZero();

		ConfirmGate.Submission wrongKind = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_FRONTEND, ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		assertThat(wrongKind.outcome()).isEqualTo(ConfirmGate.Outcome.TOOL_KIND_MISMATCH);
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(this.store.tryApplyDecisionCalls).isZero();

		PendingToolCall decided = pending(PendingToolCall.KIND_CONFIRM);
		decided.setStatus(PendingToolCall.APPROVED);
		decided.setExecuted(true);
		decided.setExecutedBy("inst-a");
		decided.setResolvedAtMs(1234L);
		this.store.putPending(RUN_ID, decided);
		ConfirmGate.Submission duplicate = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_CONFIRM, ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		PendingToolCall preserved = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(preserved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(preserved.isExecuted()).isTrue();
		assertThat(preserved.getExecutedBy()).isEqualTo("inst-a");
		assertThat(preserved.getResolvedAtMs()).isEqualTo(1234L);
		assertThat(this.store.tryApplyDecisionCalls).isZero();
	}

	@Test
	void losingDecisionGuardConvergesAsDuplicateWithoutOverwritingTheWinner() {
		this.store.tryRecordDecision(RUN_ID, CALL_ID, PendingToolCall.REJECTED);
		FrameWire wire = FrameWire.attachTo(this.out);

		ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, CALL_ID,
			PendingToolCall.KIND_CONFIRM, ORIGINAL_TASK_ID, CURRENT_TASK_ID);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		PendingToolCall stored = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(stored.getCode()).isEqualTo(ToolOutcome.CODE_REJECTED);
		assertThat(stored.getCode()).isNotEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(wire.types()).doesNotContain("tool_result", "frontend_tool_result", "confirm_decision");
	}

	private static PendingToolCall pending(String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("generative_form");
		pending.setType("function");
		pending.setArguments("{\"taskId\":42}");
		pending.setKind(kind);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setPreflight(Map.of("reportHash", "approved-hash"));
		pending.setDraftTaskId(ORIGINAL_TASK_ID);
		pending.setDraftRunId("draft-run-1");
		pending.setCreatedTaskId(43L);
		pending.setCreatedJobId(44L);
		pending.setReq(Boolean.TRUE);
		pending.setReqAtMs(111L);
		return pending;
	}

	private static final class CountingStore extends InMemoryRunStore {

		private int tryApplyDecisionCalls;

		@Override
		public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
			this.tryApplyDecisionCalls++;
			return super.tryApplyDecision(runId, pending);
		}

	}

}
