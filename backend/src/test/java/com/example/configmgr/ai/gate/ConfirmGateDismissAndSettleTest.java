package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.form.FormIssue;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 确认门的两条竞态/次序口径（2026-10-29 修复批）。
 *
 * <h2>① dismiss 抢到决策 guard 之后必须重读条目</h2>
 * {@code dismiss} 的入参 {@code pending} 是<b>抢 guard 之前</b>读到的副本。若这中间有条
 * "不带 guard 的写者"落了库（前端超时收敛、整轮取消等），旧实现随后无条件把副本改成
 * {@code FRONTEND_CANCELLED} 并发帧 —— 于是<b>已经写下的结局被覆盖</b>，同一张卡出现
 * 两帧、两个互相矛盾的结论。正确口径与 {@code doSubmitDecision} 一致：抢到 guard 后复读，
 * 非 {@code PENDING} 就按幂等回 {@code DUPLICATE}，<b>不覆盖、不发第二帧</b>。
 *
 * <h2>② 复核拒绝与重复提交不消费挂起</h2>
 * {@code inspectResult} 只做只读校验；复核被拒时条目保持 {@code PENDING}、不发结局帧；
 * 重复提交按幂等返回 {@code DUPLICATE}，不再改写已落库的结论。
 */
class ConfirmGateDismissAndSettleTest {

	private static final String SESSION_ID = "sess-1";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "dismiss-settle");

	private static final String CALL_ID = "call-form";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	/** 注册表/写出器的本地键按身份拼出：字段初始化前必须先建立本轮身份作用域。 */
	private final RequestContextUtils.SafeCloseable identityScope = RequestContextUtils.useContext(TENANT_ID, USER_ID);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final RecordingGuard guard = new RecordingGuard();

	private final LateWriterStore store = new LateWriterStore();

	/** 真实注册表 + 真实写出器（{@code properties == null} ⇒ 同步直执，帧序确定）。 */
	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final SseChatEmitter out = this.registry.of(RUN_ID);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ClaimCoordinator claimCoordinator = mock(ClaimCoordinator.class);

	private final ClaimToken claimToken = new ClaimToken("owner-dismiss", 1L, Instant.now().plusSeconds(300));

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, new AiProperties(), this.cancellations,
			this.beacon, List.of(this.guard));

	@BeforeEach
	void seedPendingFrontendForm() {
		// 真实 RunStore 每次 pending 读都是 Redis 反序列化出的新副本；替身默认返回同一引用，
		// 会让 ConfirmGate 先改副本状态再 tryApplyDecision 时被替身误判为“已决”。
		when(this.claimCoordinator.tryClaim(any())).thenReturn(Optional.of(this.claimToken));
		when(this.claimCoordinator.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		this.gate.setClaimCoordinator(this.claimCoordinator);
		this.store.setDeepCopyPending(true);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		this.store.putPending(RUN_ID, pendingForm());
	}

	@AfterEach
	void closeIdentityScope() {
		this.identityScope.close();
	}

	@Test
	void guardTableIsDefensivelyCopiedAndNullTableStillSubmits() {
		java.util.concurrent.atomic.AtomicInteger inspected = new java.util.concurrent.atomic.AtomicInteger();
		java.util.List<FrontendToolGuard> guards = new java.util.ArrayList<>();
		guards.add(new FrontendToolGuard() {
			@Override
			public boolean isSupported(String toolName) {
				return "generative_form".equals(toolName);
			}

			@Override
			public Verdict inspectResult(String argumentsJson, String resultJson) {
				inspected.incrementAndGet();
				return Verdict.reject("TEST_REJECTED", "not accepted", List.of());
			}
		});
		ConfirmGate copied = new ConfirmGate(this.store, this.registry, new AiProperties(), this.cancellations,
				this.beacon, guards);
		copied.setClaimCoordinator(this.claimCoordinator);
		guards.clear();

		ConfirmGate.Submission rejected = GateCalls.submit(copied, RUN_ID, CALL_ID, "{}", "http-post", false);
		assertThat(rejected.outcome()).as("源列表清空后门内仍持有构造时的守卫").isEqualTo(ConfirmGate.Outcome.REJECTED);
		assertThat(inspected.get()).as("守卫被调用恰好一次").isEqualTo(1);

		ConfirmGate noGuards = new ConfirmGate(this.store, this.registry, new AiProperties(), this.cancellations,
				this.beacon, null);
		noGuards.setClaimCoordinator(this.claimCoordinator);
		assertThat(GateCalls.submit(noGuards, RUN_ID, CALL_ID, "{}", "http-post", true).outcome())
				.as("null 守卫表可正常走完一次回灌").isEqualTo(ConfirmGate.Outcome.ACCEPTED);
	}

	@Test
	void walRepairForRejectedGuardWritesCanonicalRejectedCode() {
		InMemoryRunStore race = new InMemoryRunStore(true) {
			@Override
			public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
				tryRecordDecision(runId, pending.getToolCallId(), PendingToolCall.REJECTED);
				return super.tryApplyDecision(runId, pending);
			}

			@Override
			public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending, ClaimToken claim) {
				tryRecordDecision(runId, pending.getToolCallId(), PendingToolCall.REJECTED);
				return super.tryApplyDecision(runId, pending);
			}
		};
		RunSnapshot snapshot = race.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		race.save(snapshot);
		race.putPending(RUN_ID, pendingForm());
		RunRegistry raceRegistry = mock(RunRegistry.class);
		when(raceRegistry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
		ConfirmGate raceGate = new ConfirmGate(race, raceRegistry, new AiProperties(), this.cancellations,
				this.beacon, List.of());
		raceGate.setClaimCoordinator(this.claimCoordinator);

		ConfirmGate.Submission submission = GateCalls.submit(raceGate, RUN_ID, CALL_ID, "{}", "http-post", false);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		PendingToolCall stored = race.pendingRaw(RUN_ID, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(stored.getCode()).isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_REJECTED);
		assertThat(stored.effectiveCode()).isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_REJECTED);
	}

	@Test
	void dismissAfterLosingToAnotherWriterKeepsTheWrittenOutcomeAndEmitsNoFrame() {
		FrameWire wire = FrameWire.attachTo(this.out);
		// LateWriterStore 在原子决策写入前模拟另一写者把条目写成 REJECTED 并留下 decided guard（超时收敛）
		this.store.injectConcurrentWriter = true;
		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{}", "http-post", true);

		assertThat(submission.outcome()).as("抢 guard 之后复读发现已决 ⇒ 幂等拒绝").isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		PendingToolCall stored = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(stored.getStatus()).as("不得用副本覆盖别人写下的结局")
			.isEqualTo(PendingToolCall.REJECTED);
		assertThat(stored.getResultText()).contains("另一写者写下的结局");
		assertThat(wire.types()).as("同一张卡不得出现第二帧").doesNotContain("frontend_tool_result");
		assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("frontend_tool_result");
	}

	// ── 夹具 ────────────────────────────────────────────────────────────────

	@Test
	void dismissWinningTheGuardStillCancelsTheFormAndSettlesOnce() {
		FrameWire wire = FrameWire.attachTo(this.out);

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{}", "http-post", true);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall stored = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		assertThat(stored.getResultText()).contains("FRONTEND_CANCELLED");
		assertThat(wire.types().stream().filter("frontend_tool_result"::equals)).as("正常放弃照旧只有一帧").hasSize(1);
	}

	/**
	 * 从已删除的表格写控制器流程用例迁移：非表格写前端工具（{@code generative_form}）的放弃
	 * 仍必须落 {@code FRONTEND_CANCELLED}，并使用既有的固定取消文案。
	 */
	@Test
	void otherFrontendCancellationKeepsTheExistingFixedText() {
		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID, CALL_ID, null, "http-post", true);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall settled = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		assertThat(settled.getResultText()).startsWith("FRONTEND_CANCELLED：");
	}

	@Test
	void rejectedInspectionNeverConsumesThePendingEntry() {
		FrameWire wire = FrameWire.attachTo(this.out);
		this.guard.reject = true;

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{}", "http-post");

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(wire.types()).doesNotContain("frontend_tool_result");
	}

	@Test
	void duplicateSubmissionKeepsTheFirstDecision() {
		GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{\"a\":1}", "http-post", false, "ok");

		ConfirmGate.Submission duplicate = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{\"a\":1}", "http-post",
				false, "ok");

		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getResultText()).isEqualTo("{\"a\":1}");
	}

	@Test
	void duplicateWithFreshContinuationClaimDoesNotTriggerAnotherDrive() {
		RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);
		ReflectionTestUtils.setField(this.gate, "recoveryCoordinator", coordinator);
		PendingToolCall settled = pendingForm();
		settled.setStatus(PendingToolCall.FRONTEND_RESULT);
		settled.setContinuationId("dispatch-1");
		settled.setContinuationAtMs(System.currentTimeMillis());
		this.store.putPending(RUN_ID, settled);

		ConfirmGate.Submission duplicate = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{\"a\":1}", "http-post",
				false, "ok");

		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		verify(coordinator, never()).executeContinuation(anyString(), anyString(), any(), anyString());
	}

	@Test
	void duplicateWithoutContinuationClaimStillTriggersRecovery() {
		RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);
		when(coordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
				.thenReturn(RecoveryExecutionResult.of("DISPATCHED", null, SESSION_ID, RUN_ID));
		ReflectionTestUtils.setField(this.gate, "recoveryCoordinator", coordinator);
		PendingToolCall settled = pendingForm();
		settled.setStatus(PendingToolCall.FRONTEND_RESULT);
		this.store.putPending(RUN_ID, settled);

		ConfirmGate.Submission duplicate = GateCalls.submit(this.gate, RUN_ID, CALL_ID, "{\"a\":1}", "http-post",
				false, "ok");

		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		verify(coordinator).executeContinuation(eq(SESSION_ID), eq(RUN_ID), any(), anyString());
	}

	private static PendingToolCall pendingForm() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("generative_form");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setArguments("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\","
				+ "\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,\"options\":[{\"value\":\"A\"}]}]}}");
		return pending;
	}

	/** 复核器桩：可按需拒绝结果；本类只关心确认门对挂起条目的结论。 */
	private static final class RecordingGuard implements FrontendToolGuard {

		private volatile boolean reject;

		@Override
		public boolean isSupported(String toolName) {
			return "generative_form".equals(toolName);
		}

		@Override
		public Verdict inspectArguments(String argumentsJson) {
			return Verdict.accept();
		}

		@Override
		public Verdict inspectResult(String argumentsJson, String resultJson) {
			return Verdict.accept();
		}

		@Override
		public Verdict inspectResult(String runId, String toolCallId, String argumentsJson, String resultJson) {
			if (this.reject) {
				List<FormIssue> issues = List.of(FormIssue.form("VALUE_TYPE_MISMATCH", "模拟复核不过"));
				return Verdict.rejectIssues("FORM_RESULT_REJECTED", "模拟复核不过", issues);
			}
			return Verdict.accept();
		}

	}

	/** 在决策写入前注入另一写者已落库的结局（含 decided guard；模拟超时/取消侧先落库）。 */
	private static final class LateWriterStore extends InMemoryRunStore {

		private final Set<String> injected = ConcurrentHashMap.newKeySet();

		private volatile boolean injectConcurrentWriter;

		@Override
		public DecisionClaim tryRecordDecision(String runId, String toolCallId, String status) {
			injectConcurrentWriter(runId, toolCallId);
			return super.tryRecordDecision(runId, toolCallId, status);
		}

		@Override
		public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
			injectConcurrentWriter(runId, pending.getToolCallId());
			DecisionClaim result = super.tryApplyDecision(runId, pending);
			if (result.won()) {
				return result;
			}
			// 替身按真实 store 口径返回已落库 guard：条目已决但没有 guard 时上层必须失败关闭。
			String recorded = decisionOf(runId, pending.getToolCallId());
			return recorded == null ? result : new DecisionClaim(false, recorded);
		}

		private void injectConcurrentWriter(String runId, String toolCallId) {
			if (!this.injectConcurrentWriter || !this.injected.add(toolCallId)) {
				return;
			}
			PendingToolCall concurrent = pendingRaw(runId, toolCallId);
			if (concurrent != null && PendingToolCall.PENDING.equals(concurrent.getStatus())) {
				concurrent.setStatus(PendingToolCall.REJECTED);
				concurrent.setResolvedAtMs(System.currentTimeMillis());
				concurrent.setResultText("另一写者写下的结局：超时收敛");
				putPending(runId, concurrent);
				// 另一写者已落库时必须同时留下 decided guard；无 guard 的 CLAIM_LOST 按不可用失败关闭。
				super.tryRecordDecision(runId, toolCallId, PendingToolCall.REJECTED);
			}
		}

	}

}
