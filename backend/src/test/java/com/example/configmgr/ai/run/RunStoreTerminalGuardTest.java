package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 4 Step 1 / AR-05：<b>取消优先终态守卫</b>的 FAILED 一侧（批次2）。
 *
 * <h2>为什么 DONE 的守卫不够</h2>
 * {@code RunStore#save} 原先只对 {@code status=DONE} 走"当前快照是取消态 ⇒ 拒写"的原子 CAS
 * （W-30）。可失败出口（{@code fail()} / {@code emptyReply()} / {@code AiController} 的环外异常）
 * 写的是 <b>FAILED</b>，走的还是普通 {@code SET} —— 于是一条并发取消先落库后，失败出口照样能把
 * {@code CANCELLED} 盖成 {@code FAILED}，用户看到的"已取消"被改写成"失败"（与 DONE 那一侧的
 * 症状同族，只是方向相反）。
 *
 * <p>本类锁三件事：
 * <ol>
 * <li><b>无租约（plain）分支</b>：CANCELLED 之后的 FAILED 写必须被拒，快照仍是取消态；</li>
 * <li><b>持租（fenced）分支</b>：同上，且 fence/epoch 语义不变；</li>
 * <li><b>普通 FAILED 仍照写</b>（守卫只拦"取消态"，不拦"失败覆盖失败/运行中"）——
 *     否则守卫会变成"失败再也写不进去"的另一个坑。</li>
 * </ol>
 *
 * <p>底座 = {@link FakeLeaseRedis}（按脚本正文标记复刻 Lua 语义），不起真实 Redis：
 * 断言的是"脚本语义"，不是"脚本原文"。
 */
class RunStoreTerminalGuardTest {

	private static final String PLAIN = "guard-failed-plain";

	private static final String FENCED = "guard-failed-fenced";

	private static final String ORDINARY = "guard-failed-ordinary";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.BeforeEach
	void bindIdentity() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final LeaseService leases = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"guard-inst");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);

	/**
	 * <b>本批唯一实跑的聚焦用例</b>（RED → GREEN）：续跑的状态转换（FAILED → RUNNING）
	 * 不得在并发取消之后把 CANCELLED 改回 RUNNING。
	 *
	 * <p>为什么它比"FAILED 不得覆盖 CANCELLED"更关键：{@code ResumeService} 的续跑入口
	 * 在入口检查（{@code cancelStateOutcome}）通过之后才写 RUNNING，检查与写之间没有原子性 ——
	 * 取消恰在这段窗口落库时，旧实现的普通 {@code save} 会把取消终态直接翻案，随后前端重挂到
	 * 一条"其实已被用户停止"的轮上。守卫必须覆盖<b>所有非取消状态</b>，不只是终态。
	 */
	@Test
	void runningRetryWriteCannotOverwriteCancelledWithoutLease() {
		this.store.save(snapshot(PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));

		this.store.save(snapshot(PLAIN, RunSnapshot.RUNNING, false, null));

		RunSnapshot after = this.store.get(PLAIN);
		assertThat(after.getStatus()).as("重跑状态转换不得把 CANCELLED 改成 RUNNING").isEqualTo(RunSnapshot.CANCELLED);
		assertThat(after.isCancelled()).as("取消位不得被重跑写清掉").isTrue();
	}

	/**
	 * 可判定变体（只写不跑）：重跑/续跑的状态转换必须能读到"被取消守卫拒写"这一事实，
	 * 否则调用方无从分支，仍会交棒驱动。
	 */
	@Test
	void statusTransitionReportsRefusalWhenCancelled() {
		this.store.save(snapshot(PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));

		boolean written = this.store.isStatusSavedUnlessCancelled(snapshot(PLAIN, RunSnapshot.RUNNING, false, null));

		assertThat(written).as("取消态拒写 ⇒ false（调用方必须返回取消语义、不得驱动）").isFalse();
		assertThat(this.store.get(PLAIN).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
	}

	/** 失败终态不得覆盖取消终态（无租约分支；与聚焦用例同一条守卫，只写不跑）。 */
	@Test
	void failedSaveCannotOverwriteCancelledWithoutLease() {
		this.store.save(snapshot(PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));

		this.store.save(snapshot(PLAIN, RunSnapshot.FAILED, false, "UPSTREAM_CONNECTION_BROKEN：连接中断"));

		RunSnapshot after = this.store.get(PLAIN);
		assertThat(after.getStatus()).as("取消优先：FAILED 不得覆盖 CANCELLED").isEqualTo(RunSnapshot.CANCELLED);
		assertThat(after.isCancelled()).as("取消位不得被失败写清掉").isTrue();
		assertThat(after.getError()).as("取消的 error 不得被失败码覆盖").contains("AI_RUN_CANCELLED");
	}

	/** 持租分支同理：fence 校验照旧先跑，取消态判定在同一个原子步内。 */
	@Test
	void failedSaveCannotOverwriteCancelledUnderALease() {
		LeaseService.Lease lease = this.store.tryAcquireRunLease(FENCED).orElseThrow();
		try {
			this.store.save(snapshot(FENCED, RunSnapshot.RUNNING, false, null));
			assertThat(this.store.runLeaseAuthority(FENCED)).isEqualTo(LeaseService.LeaseAuthority.HELD);
			this.store.save(snapshot(FENCED, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));

			this.store.save(snapshot(FENCED, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容"));

			RunSnapshot after = this.store.get(FENCED);
			assertThat(after.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
			assertThat(after.isCancelled()).isTrue();
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	/** 守卫不是"失败一律写不进去"：没有取消态时 FAILED 必须真的落库（守住可用性一侧）。 */
	@Test
	void ordinaryFailureStillLands() {
		this.store.save(snapshot(ORDINARY, RunSnapshot.RUNNING, false, null));

		this.store.save(snapshot(ORDINARY, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容"));

		RunSnapshot after = this.store.get(ORDINARY);
		assertThat(after.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(after.getError()).contains("EMPTY_REPLY");
	}

	@Test
	void cancelledTerminalGuardPreservesExecutionLedgerFinalFact() {
		this.store.save(snapshot(PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-terminal-final-fact");
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
		pending.setCreatedJobId(501L);
		pending.setJobStatus("RUNNING");
		Map<String, Object> target = new java.util.LinkedHashMap<>();
		target.put("taskId", "7");
		target.put("jobId", "501");
		Map<String, Object> finalFact = Map.of("target", target, "message", "导出作业已创建");
		pending.setPreflight(Map.of("reportHash", "approved-hash", "finalFact", finalFact));

		this.store.appendLedger(PLAIN, pending, "导出作业已创建");
		this.store.save(snapshot(PLAIN, RunSnapshot.FAILED, false, "UPSTREAM_CONNECTION_BROKEN：连接中断"));

		assertThat(this.store.get(PLAIN).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(this.store.ledger(PLAIN)).singleElement().satisfies(record -> assertThat(record)
				.containsEntry("preflightHash", "approved-hash")
				.containsEntry("jobStatus", "RUNNING")
				.containsEntry("finalFact", finalFact));
	}

	/**
	 * 可判定变体：三个失败出口（{@code fail()} / {@code emptyReply()} / {@code AiController} 环外异常）
	 * 共用的入口要把"这一笔到底写没写"如实返回 —— 被拒时调用方不得再发失败终帧。
	 */
	@Test
	void guardedTerminalWriteReportsRefusal() {
		this.store.save(snapshot(PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消"));

		boolean written = this.store.isTerminalSavedUnlessCancelled(
				snapshot(PLAIN, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容"));

		assertThat(written).as("被取消态拒写 ⇒ false（调用方据此不发失败终帧）").isFalse();
		assertThat(this.store.get(PLAIN).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
	}

	/**
	 * AR-10 第 3 条（批次2）：<b>armed 跨 park 持久化</b> —— 武装事实与"武装后被拦下的批次数"
	 * 写进已有的轮次快照（同一键族 / 同一 TTL，不新增键、不碰 DB），且<b>只升不降</b>。
	 */
	@Test
	void turnBudgetArmedStateIsPersistedAndMonotonic() {
		this.store.save(snapshot(ORDINARY, RunSnapshot.RUNNING, false, null));

		this.store.markTurnBudget(ORDINARY, 1_700_000_000_000L, 1);

		RunSnapshot armed = this.store.get(ORDINARY);
		assertThat(armed.getBudgetArmedAtMs()).as("武装时刻落快照").isEqualTo(1_700_000_000_000L);
		assertThat(armed.getBudgetSkippedBatches()).isEqualTo(1);
		assertThat(armed.asMap()).containsEntry("budgetArmedAtMs", "1700000000000");

		// 迟到/并发的较小值不得把已武装改回未武装、也不得把已拦下的批次改小
		this.store.markTurnBudget(ORDINARY, 0L, 0);
		RunSnapshot stillArmed = this.store.get(ORDINARY);
		assertThat(stillArmed.getBudgetArmedAtMs()).isEqualTo(1_700_000_000_000L);
		assertThat(stillArmed.getBudgetSkippedBatches()).isEqualTo(1);
	}

	// ── Task 2: 挂起轮原子保护、显式意图与拒写失败关闭 ─────────────────────────

	private static final String SUSPENDED_PLAIN = "guard-suspended-plain";

	private static final String SUSPENDED_FENCED = "guard-suspended-fenced";

	private static final String SUSPENDED_EMPTY = "guard-suspended-empty";

	private static final String SUSPENDED_MISSING_FIELD = "guard-suspended-missing-field";

	private static final String SCRIPT_NULL = "guard-script-null";

	private static final String IN_MEMORY_SUSPENDED = "guard-in-memory-suspended";

	@Test
	void ordinaryWritesCannotOverwriteSuspendedToolRoundWithoutLease() {
		this.store.save(suspendedSnapshot(SUSPENDED_PLAIN, 1));

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(SUSPENDED_PLAIN, RunSnapshot.RUNNING, false, null)))
			.as("普通 RUNNING 不得覆盖 SUSPENDED+inFlight").isFalse();
		assertThat(this.store.isTerminalSavedUnlessCancelled(
				snapshot(SUSPENDED_PLAIN, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容")))
			.as("普通 FAILED 不得覆盖 SUSPENDED+inFlight").isFalse();
		this.store.save(snapshot(SUSPENDED_PLAIN, RunSnapshot.DONE, false, null));

		RunSnapshot after = this.store.get(SUSPENDED_PLAIN);
		assertThat(after.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(after.getInFlightToolCalls()).hasSize(1);
		assertThat(this.fake.strings.get(this.store.runStateKey(SUSPENDED_PLAIN))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void ordinaryRunWriteStillRefusesMatchingSuspendedToolHopBatch() {
		String id = "guard-tool-hop-ordinary";
		RunSnapshot suspended = snapshot(id, RunSnapshot.SUSPENDED, false, null);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-1");
		pending.setName("list_config_defs");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		suspended.setInFlightToolCalls(List.of(pending));
		this.store.save(suspended);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
			.as("普通写没有 bypass：即使 inFlight 与当前批次一致也拒绝").isFalse();
		assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(this.store.get(id).getInFlightToolCalls()).hasSize(1);
	}

	@Test
	void toolHopSettledIntentAllowsExactOrderedInFlightMatchWithoutLease() {
		String id = "guard-tool-hop-plain";
		this.store.save(toolHopSuspended(id, "call-1", "call-2"));
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
			.as("普通写没有 bypass").isFalse();
		assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.FAILED, false, "TOOL_HOP_TO_FAILED：x"), List.of("call-1", "call-2")))
			.as("tool-hop-settled 只允许 RUNNING 目标").isFalse();
		assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.CANCELLED, false, null), List.of("call-1", "call-2")))
			.as("tool-hop-settled 不得借 CANCELLED 目标绕过 RUNNING 目标绑定").isFalse();
		assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(this.store.get(id).getInFlightToolCalls()).hasSize(2);
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.RUNNING, false, null), List.of()))
			.as("空期望列表拒绝").isFalse();

		List<List<String>> wrongCases = List.of(List.of("call-old", "call-2"), List.of("call-1"),
				List.of("call-1", "call-2", "call-3"), List.of("call-2", "call-1"), List.of("call-1", "  "));
		for (List<String> wrong : wrongCases) {
			assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.RUNNING, false, null), wrong))
				.as("不匹配的期望 toolCallId 必须拒绝: " + wrong).isFalse();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
			assertThat(this.store.get(id).getInFlightToolCalls()).hasSize(2);
			assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
		}

		RunSnapshot target = snapshot(id, RunSnapshot.RUNNING, false, null);
		target.setRound(7);
		assertThat(this.store.isToolHopSettledSavedUnlessCancelled(target, List.of("call-1", "call-2"))).isTrue();
		RunSnapshot after = this.store.get(id);
		assertThat(after.getStatus()).isEqualTo(RunSnapshot.RUNNING);
		assertThat(after.getInFlightToolCalls()).isEmpty();
		assertThat(after.getRound()).isEqualTo(7);
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.RUNNING);
	}

	@Test
	void toolHopSettledIntentAllowsExactOrderedInFlightMatchUnderLease() {
		String id = "guard-tool-hop-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.store.save(toolHopSuspended(id, "call-1"));
			String fenceKey = this.store.fenceKey(id);
			String fenceBefore = this.fake.strings.get(fenceKey);
			assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.CANCELLED, false, null), List.of("call-1")))
				.as("持租工具跳结算不得借 CANCELLED 目标绕过 RUNNING 目标绑定").isFalse();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
			assertThat(this.store.get(id).getInFlightToolCalls()).hasSize(1);
			assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
			assertThat(this.fake.strings.get(fenceKey)).isEqualTo(fenceBefore);
			assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.RUNNING, false, null), List.of("call-old"))).isFalse();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);

			this.fake.strings.put(fenceKey, "5");
			assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.RUNNING, false, null), List.of("call-1")))
				.as("陈旧 fence 必须拒绝工具跳结算").isFalse();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
			assertThat(this.fake.strings.get(fenceKey)).isEqualTo("5");

			this.fake.strings.put(fenceKey, "1");
			assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.RUNNING, false, null), List.of("call-1"))).isTrue();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.RUNNING);
			assertThat(this.store.get(id).getInFlightToolCalls()).isEmpty();
			assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.RUNNING);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void toolHopSettledIntentRejectsIllegalSourcesWithoutLease() {
		assertToolHopInvalidSources(false);
	}

	@Test
	void toolHopSettledIntentRejectsIllegalSourcesUnderLease() {
		assertToolHopInvalidSources(true);
	}

	private void assertToolHopInvalidSources(boolean fenced) {
		String id = "guard-tool-hop-source-" + (fenced ? "fenced" : "plain");
		String runKey = this.store.runKey(id);
		String stateKey = this.store.runStateKey(id);
		String fenceKey = this.store.fenceKey(id);
		LeaseService.Lease lease = fenced ? this.store.tryAcquireRunLease(id).orElseThrow() : null;
		try {
			String fenceBefore = this.fake.strings.get(fenceKey);
			for (String[] item : toolHopInvalidSources()) {
				String state = item[0];
				String raw = item[1];
				this.fake.strings.remove(runKey);
				this.fake.strings.remove(stateKey);
				if (state != null) {
					this.fake.strings.put(stateKey, state);
				}
				if (raw != null) {
					this.fake.strings.put(runKey, raw);
				}
				assertThat(this.store.isToolHopSettledSavedUnlessCancelled(
						snapshot(id, RunSnapshot.RUNNING, false, null), List.of("c1")))
					.as("工具跳结算不得越过非法源 case=" + item[2]).isFalse();
				assertThat(this.fake.strings.get(runKey)).as("快照不变 case=" + item[2]).isEqualTo(raw);
				assertThat(this.fake.strings.get(stateKey)).as("状态键不变 case=" + item[2]).isEqualTo(state);
				if (fenced) {
					assertThat(this.fake.strings.get(fenceKey)).as("fence 不变 case=" + item[2])
						.isEqualTo(fenceBefore);
				}
			}
		}
		finally {
			if (lease != null) {
				this.leases.isReleased(lease);
			}
		}
	}

	private static List<String[]> toolHopInvalidSources() {
		String inflightOne = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}";
		return List.of(
				new String[] { RunSnapshot.SUSPENDED, null, "missing-snapshot" },
				new String[] { RunSnapshot.SUSPENDED, "{bad", "bad-json" },
				new String[] { RunSnapshot.SUSPENDED, "[]", "top-array" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}", "empty-array" },
				new String[] { RunSnapshot.SUSPENDED, "{\"status\":\"SUSPENDED\"}", "missing-field" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}", "empty-object" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{\"a\":1}}", "non-empty-object" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":\"oops\"}", "scalar" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"\"}]}",
						"empty-tool-call-id" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{}]}", "missing-tool-call-id" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":123}]}",
						"non-string-tool-call-id" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[\"c1\"]}", "non-object-entry" },
				new String[] { RunSnapshot.RUNNING, inflightOne, "state-not-suspended" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"RUNNING\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						"snapshot-not-suspended" },
				new String[] { null, inflightOne, "missing-state-key" },
				new String[] { RunSnapshot.CANCELLED, inflightOne, "cancelled-state" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"cancelled\":true,\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						"cancelled-snapshot" });
	}

	@Test
	void inMemoryToolHopSettledIntentMatchesOrderedInFlight() {
		InMemoryRunStore memory = new InMemoryRunStore();
		String id = "guard-in-memory-tool-hop";
		RunSnapshot suspended = suspendedSnapshot(id, 2);
		List<PendingToolCall> inflight = new ArrayList<>();
		for (String callId : List.of("call-1", "call-2")) {
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId(callId);
			pending.setName("list_config_defs");
			pending.setKind(PendingToolCall.KIND_BACKEND);
			pending.setStatus(PendingToolCall.PENDING);
			inflight.add(pending);
		}
		suspended.setInFlightToolCalls(inflight);
		memory.save(suspended);
		assertThat(memory.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
			.as("普通写没有 bypass").isFalse();
		List<List<String>> wrongCases = List.of(List.of("call-1"), List.of("call-1", "call-2", "call-3"),
				List.of("call-2", "call-1"), List.of("call-old", "call-2"), List.of("call-1", " "), List.of());
		for (List<String> wrong : wrongCases) {
			assertThat(memory.isToolHopSettledSavedUnlessCancelled(
					snapshot(id, RunSnapshot.RUNNING, false, null), wrong))
				.as("不匹配的期望 toolCallId 必须拒绝: " + wrong).isFalse();
			assertThat(memory.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		}
		assertThat(memory.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.FAILED, false, "TOOL_HOP_TO_FAILED：x"), List.of("call-1", "call-2")))
			.as("tool-hop-settled 只允许 RUNNING 目标").isFalse();
		assertThat(memory.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.CANCELLED, false, null), List.of("call-1", "call-2")))
			.as("InMemory tool-hop-settled 同样拒绝 CANCELLED 目标").isFalse();
		assertThat(memory.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);

		assertThat(memory.isToolHopSettledSavedUnlessCancelled(
				snapshot(id, RunSnapshot.RUNNING, false, null), List.of("call-1", "call-2"))).isTrue();
		assertThat(memory.get(id).getStatus()).isEqualTo(RunSnapshot.RUNNING);
		assertThat(memory.get(id).getInFlightToolCalls()).isEmpty();

		String running = "guard-in-memory-tool-hop-running";
		memory.save(snapshot(running, RunSnapshot.RUNNING, false, null));
		assertThat(memory.isToolHopSettledSavedUnlessCancelled(
				snapshot(running, RunSnapshot.RUNNING, false, null), List.of("call-1")))
			.as("RUNNING 源不是受保护挂起轮，工具跳结算拒绝").isFalse();
	}

	@Test
	void ordinaryWritesCannotOverwriteSuspendedToolRoundUnderLease() {
		LeaseService.Lease lease = this.store.tryAcquireRunLease(SUSPENDED_FENCED).orElseThrow();
		try {
			this.store.save(suspendedSnapshot(SUSPENDED_FENCED, 1));

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(SUSPENDED_FENCED, RunSnapshot.RUNNING, false, null)))
				.as("持租普通 RUNNING 不得覆盖 SUSPENDED+inFlight").isFalse();
			assertThat(this.store.isTerminalSavedUnlessCancelled(
					snapshot(SUSPENDED_FENCED, RunSnapshot.FAILED, false, "UPSTREAM_CONNECTION_BROKEN：连接中断")))
				.as("持租普通 FAILED 不得覆盖 SUSPENDED+inFlight").isFalse();
			this.store.save(snapshot(SUSPENDED_FENCED, RunSnapshot.DONE, false, null));

			RunSnapshot after = this.store.get(SUSPENDED_FENCED);
			assertThat(after.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
			assertThat(after.getInFlightToolCalls()).hasSize(1);
			assertThat(this.fake.strings.get(this.store.runStateKey(SUSPENDED_FENCED))).isEqualTo(RunSnapshot.SUSPENDED);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void cancelledAndSuspendedSameStateUpdatesRemainAllowedOnSuspendedToolRound() {
		this.store.save(suspendedSnapshot(SUSPENDED_PLAIN, 1));
		RunSnapshot suspendedUpdate = suspendedSnapshot(SUSPENDED_PLAIN, 1);
		suspendedUpdate.setFinalText("挂起期元数据推进");

		assertThat(this.store.isStatusSavedUnlessCancelled(suspendedUpdate))
			.as("目标 SUSPENDED 的挂起/元数据更新必须放行").isTrue();
		assertThat(this.store.isStatusSavedUnlessCancelled(
				snapshot(SUSPENDED_PLAIN, RunSnapshot.CANCELLED, true, "AI_RUN_CANCELLED：本轮由用户取消")))
			.as("目标 CANCELLED 必须放行").isTrue();

		RunSnapshot after = this.store.get(SUSPENDED_PLAIN);
		assertThat(after.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(after.isCancelled()).isTrue();
	}

	@Test
	void suspendedWithoutInFlightDoesNotBlockOrdinaryWrites() {
		this.store.save(suspendedSnapshot(SUSPENDED_EMPTY, 0));
		this.store.save(snapshot(SUSPENDED_EMPTY, RunSnapshot.DONE, false, null));
		assertThat(this.store.get(SUSPENDED_EMPTY).getStatus()).isEqualTo(RunSnapshot.DONE);

		this.fake.strings.put(this.store.runKey(SUSPENDED_MISSING_FIELD),
				"{\"status\":\"SUSPENDED\",\"runId\":\"" + SUSPENDED_MISSING_FIELD + "\"}");
		this.fake.strings.put(this.store.runStateKey(SUSPENDED_MISSING_FIELD), RunSnapshot.SUSPENDED);
		this.store.save(snapshot(SUSPENDED_MISSING_FIELD, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容"));
		assertThat(this.store.get(SUSPENDED_MISSING_FIELD).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void suspendedStateWithMissingSnapshotFailsClosed() {
		String id = "guard-suspended-missing-snapshot";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null))).isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isNull();
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void suspendedStateWithBadJsonSnapshotFailsClosed() {
		String id = "guard-suspended-bad-json";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id), "{bad-json");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null))).isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo("{bad-json");
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void suspendedStateWithInvalidInFlightFieldFailsClosed() {
		String id = "guard-suspended-invalid-inflight";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":\"oops\"}");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
			.isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id)))
			.isEqualTo("{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":\"oops\"}");
	}

	@Test
	void suspendedStateWithObjectInFlightFieldFailsClosed() {
		String id = "guard-suspended-object-inflight";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{\"a\":1}}");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null))).isFalse();
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void missingStateKeyWithUnreadableSnapshotFailsClosed() {
		String id = "guard-missing-state-bad-json";
		this.fake.strings.put(this.store.runKey(id), "{bad-json");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
			.isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo("{bad-json");
	}

	@Test
	void nonSuspendedStateKeyWithUnreadableSnapshotFailsClosed() {
		String id = "guard-running-state-bad-json";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.RUNNING);
		this.fake.strings.put(this.store.runKey(id), "{bad-json");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null))).isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo("{bad-json");
	}

	@Test
	void scriptNullIsRefusedWithoutPlainFallbackOrSuccessLinkage() {
		this.store.save(snapshot(SCRIPT_NULL, RunSnapshot.RUNNING, false, null));
		String snapshotBefore = this.fake.strings.get(this.store.runKey(SCRIPT_NULL));
		String stateBefore = this.fake.strings.get(this.store.runStateKey(SCRIPT_NULL));
		String sessionCurrentKey = this.store.sessionCurrentKey("session-" + SCRIPT_NULL);
		String sessionBefore = this.fake.strings.get(sessionCurrentKey);
		this.fake.snapshotWriteScriptReturnsNull = true;
		try {
			assertThat(this.store.isStatusSavedUnlessCancelled(
					snapshot(SCRIPT_NULL, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容")))
				.as("脚本返回 null 必须按未写失败关闭").isFalse();
		}
		finally {
			this.fake.snapshotWriteScriptReturnsNull = false;
		}

		assertThat(this.fake.strings.get(this.store.runKey(SCRIPT_NULL))).isEqualTo(snapshotBefore);
		assertThat(this.fake.strings.get(this.store.runStateKey(SCRIPT_NULL))).isEqualTo(stateBefore);
		assertThat(this.fake.strings.get(sessionCurrentKey)).isEqualTo(sessionBefore);
		assertThat(this.store.get(SCRIPT_NULL).getStatus()).isEqualTo(RunSnapshot.RUNNING);
	}

	@Test
	void inMemoryStoreRefusesOrdinaryWritesOverSuspendedToolRound() {
		InMemoryRunStore memory = new InMemoryRunStore();
		memory.save(suspendedSnapshot(IN_MEMORY_SUSPENDED, 1));

		assertThat(memory.isStatusSavedUnlessCancelled(snapshot(IN_MEMORY_SUSPENDED, RunSnapshot.RUNNING, false, null)))
			.isFalse();
		assertThat(memory.isTerminalSavedUnlessCancelled(
				snapshot(IN_MEMORY_SUSPENDED, RunSnapshot.FAILED, false, "EMPTY_REPLY：本轮未返回内容"))).isFalse();
		memory.save(snapshot(IN_MEMORY_SUSPENDED, RunSnapshot.DONE, false, null));

		assertThat(memory.get(IN_MEMORY_SUSPENDED).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(memory.get(IN_MEMORY_SUSPENDED).getInFlightToolCalls()).hasSize(1);
	}

	@Test
	void suspendedEmptyObjectInFlightFailsClosedWithoutLease() {
		String id = "guard-suspended-empty-object";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
			.as("SUSPENDED + inFlightToolCalls={} 必须失败关闭").isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id)))
			.isEqualTo("{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}");
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void suspendedEmptyObjectInFlightFailsClosedUnderLease() {
		String id = "guard-suspended-empty-object-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			this.fake.strings.put(this.store.runKey(id),
					"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}");

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
				.as("持租脚本同样必须拒绝空对象 inFlightToolCalls").isFalse();
			assertThat(this.fake.strings.get(this.store.runKey(id)))
				.isEqualTo("{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}");
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "[]", "[1]" })
	void suspendedTopLevelNonObjectSnapshotFailsClosedWithoutLease(String raw) {
		String id = "guard-suspended-top-array-" + raw.length();
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id), raw);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
			.as("顶层非对象 JSON 必须失败关闭 raw=" + raw).isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
		assertThat(this.fake.strings.get(this.store.runStateKey(id))).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@ParameterizedTest
	@ValueSource(strings = { "[]", "[1]" })
	void suspendedTopLevelNonObjectSnapshotFailsClosedUnderLease(String raw) {
		String id = "guard-suspended-top-array-fenced-" + raw.length();
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			this.fake.strings.put(this.store.runKey(id), raw);

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
				.as("持租脚本同样拒绝顶层非对象 JSON raw=" + raw).isFalse();
			assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void missingStateKeyWithTopLevelNonObjectSnapshotFailsClosed() {
		String id = "guard-missing-state-top-array";
		this.fake.strings.put(this.store.runKey(id), "[1]");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null))).isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo("[1]");
	}

	@Test
	void inFlightKeyTextInsideOtherStringDoesNotBypassEmptyObjectGuard() {
		String id = "guard-spoof-inflight-key";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		String raw = "{\"status\":\"SUSPENDED\",\"note\":\"\\\"inFlightToolCalls\\\":[]\",\"inFlightToolCalls\":{}}";
		this.fake.strings.put(this.store.runKey(id), raw);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
			.as("字符串内的伪键文本不得绕过真实空对象字段的失败关闭").isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
	}

	@Test
	void suspendedExplicitEmptyArrayInFlightRemainsAllowedWithoutLease() {
		String id = "guard-suspended-empty-array";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(id),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}");

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
			.as("显式空数组 [] 是非挂起工具轮，不得误拦").isTrue();
		assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	@Test
	void suspendedExplicitEmptyArrayInFlightRemainsAllowedUnderLease() {
		String id = "guard-suspended-empty-array-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			this.fake.strings.put(this.store.runKey(id),
					"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\": [ ]}");

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
				.as("持租脚本也不得误拦合法空数组（含空白）").isTrue();
			assertThat(this.store.get(id).getStatus()).isEqualTo(RunSnapshot.FAILED);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void trailingGarbageAfterSnapshotJsonFailsClosedWithoutLease() {
		String id = "guard-suspended-trailing-garbage";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		String raw = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]} garbage";
		this.fake.strings.put(this.store.runKey(id), raw);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
			.as("快照 JSON 尾部非空白垃圾必须失败关闭").isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
	}

	@Test
	void trailingGarbageAfterSnapshotJsonFailsClosedUnderLease() {
		String id = "guard-suspended-trailing-garbage-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			String raw = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]} garbage";
			this.fake.strings.put(this.store.runKey(id), raw);

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
				.as("持租脚本同样拒绝尾部非空白垃圾").isFalse();
			assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void duplicateInFlightKeyWithEmptyObjectThenArrayFailsClosedWithoutLease() {
		String id = "guard-duplicate-inflight-object-array";
		this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
		String raw = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{},\"inFlightToolCalls\":[]}";
		this.fake.strings.put(this.store.runKey(id), raw);

		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null)))
			.as("重复 inFlightToolCalls（{} 在前）一律失败关闭").isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
	}

	@Test
	void duplicateInFlightKeyWithEmptyObjectThenArrayFailsClosedUnderLease() {
		String id = "guard-duplicate-inflight-object-array-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			String raw = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{},\"inFlightToolCalls\":[]}";
			this.fake.strings.put(this.store.runKey(id), raw);

			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
				.as("持租脚本同样拒绝重复 inFlightToolCalls").isFalse();
			assertThat(this.fake.strings.get(this.store.runKey(id))).isEqualTo(raw);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void duplicateEmptyArrayInFlightKeysFailClosedWithoutLeaseAndUnderLease() {
		String plainId = "guard-duplicate-inflight-array-array";
		this.fake.strings.put(this.store.runStateKey(plainId), RunSnapshot.SUSPENDED);
		String raw = "{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[],\"inFlightToolCalls\":[]}";
		this.fake.strings.put(this.store.runKey(plainId), raw);
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(plainId, RunSnapshot.DONE, false, null)))
			.as("重复空数组 inFlightToolCalls 也是非法重复，失败关闭").isFalse();
		assertThat(this.fake.strings.get(this.store.runKey(plainId))).isEqualTo(raw);

		String fencedId = "guard-duplicate-inflight-array-array-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(fencedId).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(fencedId), RunSnapshot.SUSPENDED);
			this.fake.strings.put(this.store.runKey(fencedId), raw);
			assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(fencedId, RunSnapshot.FAILED, false, "EMPTY_REPLY：x")))
				.as("持租脚本同样拒绝重复空数组键").isFalse();
			assertThat(this.fake.strings.get(this.store.runKey(fencedId))).isEqualTo(raw);
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void rawShapeScanOnlyRunsForEmptyTableAmbiguityAndNeverForExplicitIntent() {
		String nonEmptyId = "guard-scan-nonempty";
		this.fake.strings.put(this.store.runStateKey(nonEmptyId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(nonEmptyId),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}");

		this.fake.resetInflightShapeScans();
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(nonEmptyId, RunSnapshot.DONE, false, null)))
			.as("cjson 已证非空数组：普通写直接拒绝").isFalse();
		assertThat(this.fake.inflightShapeScans()).as("非空数组普通写不得扫描 raw JSON").isZero();

		String resumeId = "guard-scan-resume";
		this.fake.strings.put(this.store.runStateKey(resumeId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(resumeId),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isResumeRunningSavedUnlessCancelled(snapshot(resumeId, RunSnapshot.RUNNING, false, null)))
			.as("合法非空挂起轮的显式 resume 放行").isTrue();
		assertThat(this.fake.inflightShapeScans()).as("显式 resume 直接短路，不得扫描 raw JSON").isZero();

		String goneId = "guard-scan-provider-gone";
		this.fake.strings.put(this.store.runStateKey(goneId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(goneId),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isProviderGoneFailedSavedUnlessCancelled(
				snapshot(goneId, RunSnapshot.FAILED, false, "PROVIDER_GONE：x")))
			.as("合法非空挂起轮的显式 provider-gone 放行").isTrue();
		assertThat(this.fake.inflightShapeScans()).as("显式 provider-gone 直接短路，不得扫描 raw JSON").isZero();

		String emptyArrayId = "guard-scan-empty-array";
		this.fake.strings.put(this.store.runStateKey(emptyArrayId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(emptyArrayId),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(emptyArrayId, RunSnapshot.DONE, false, null)))
			.as("空数组经原始形态扫描后确认合法放行").isTrue();
		assertThat(this.fake.inflightShapeScans()).as("空 table 歧义才扫描一次").isEqualTo(1);

		String emptyObjectId = "guard-scan-empty-object";
		this.fake.strings.put(this.store.runStateKey(emptyObjectId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(emptyObjectId),
				"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(emptyObjectId, RunSnapshot.DONE, false, null)))
			.as("空对象经原始形态扫描后失败关闭").isFalse();
		assertThat(this.fake.inflightShapeScans()).as("空对象同样是一次空 table 歧义扫描").isEqualTo(1);

		String absentId = "guard-scan-absent";
		this.fake.strings.put(this.store.runStateKey(absentId), RunSnapshot.SUSPENDED);
		this.fake.strings.put(this.store.runKey(absentId), "{\"status\":\"SUSPENDED\"}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(absentId, RunSnapshot.DONE, false, null))).isTrue();
		assertThat(this.fake.inflightShapeScans()).as("字段缺省不进入歧义扫描").isZero();

		String runningId = "guard-scan-running";
		this.fake.strings.put(this.store.runStateKey(runningId), RunSnapshot.RUNNING);
		this.fake.strings.put(this.store.runKey(runningId), "{\"status\":\"RUNNING\"}");
		this.fake.resetInflightShapeScans();
		assertThat(this.store.isStatusSavedUnlessCancelled(
				snapshot(runningId, RunSnapshot.FAILED, false, "EMPTY_REPLY：x"))).isTrue();
		assertThat(this.fake.inflightShapeScans()).as("非挂起状态不扫描 raw JSON").isZero();
	}

	@Test
	void rawShapeScanIsAlsoSkippedForNonEmptyExplicitIntentUnderLease() {
		String id = "guard-scan-resume-fenced";
		LeaseService.Lease lease = this.store.tryAcquireRunLease(id).orElseThrow();
		try {
			this.fake.strings.put(this.store.runStateKey(id), RunSnapshot.SUSPENDED);
			this.fake.strings.put(this.store.runKey(id),
					"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}");
			this.fake.resetInflightShapeScans();

			assertThat(this.store.isResumeRunningSavedUnlessCancelled(snapshot(id, RunSnapshot.RUNNING, false, null)))
				.as("持租显式 resume 放行").isTrue();
			assertThat(this.fake.inflightShapeScans()).as("持租显式意图同样不得扫描 raw JSON").isZero();
		}
		finally {
			this.leases.isReleased(lease);
		}
	}

	@Test
	void explicitResumeAndProviderGoneIntentsAllowOnlyTheirBoundTransitions() {
		String resumeId = "guard-explicit-resume";
		this.store.save(suspendedSnapshot(resumeId, 1));
		assertThat(this.store.isStatusSavedUnlessCancelled(snapshot(resumeId, RunSnapshot.RUNNING, false, null)))
			.as("普通写没有 bypass").isFalse();
		assertThat(this.store.isResumeRunningSavedUnlessCancelled(snapshot(resumeId, RunSnapshot.RUNNING, false, null)))
			.as("显式 resume 意图 + RUNNING 目标允许 SUSPENDED+inFlight → RUNNING").isTrue();
		assertThat(this.store.get(resumeId).getStatus()).isEqualTo(RunSnapshot.RUNNING);

		String goneId = "guard-explicit-provider-gone";
		this.store.save(suspendedSnapshot(goneId, 1));
		assertThat(this.store.isTerminalSavedUnlessCancelled(
				snapshot(goneId, RunSnapshot.FAILED, false, "PROVIDER_GONE：端点已删除")))
			.as("普通 FAILED 写没有 bypass").isFalse();
		assertThat(this.store.isProviderGoneFailedSavedUnlessCancelled(
				snapshot(goneId, RunSnapshot.FAILED, false, "PROVIDER_GONE：端点已删除")))
			.as("显式 provider-gone 意图 + FAILED 目标允许 SUSPENDED+inFlight → FAILED").isTrue();
		assertThat(this.store.get(goneId).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void luaRefusesIntentTargetMismatchAndUnknownIntent() throws Exception {
		String id = "guard-intent-contract";
		this.store.save(snapshot(id, RunSnapshot.RUNNING, false, null));
		String runKey = this.store.runKey(id);
		String stateKey = this.store.runStateKey(id);
		String before = this.fake.strings.get(runKey);
		String beforeState = this.fake.strings.get(stateKey);
		RedisScript<Long> plainScript = (RedisScript<Long>) org.springframework.test.util.ReflectionTestUtils
			.getField(RunStore.class, "TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT");
		String resumeToFailed = this.mapper.writeValueAsString(
				snapshot(id, RunSnapshot.FAILED, false, "RESUME_TO_FAILED：x"));
		String goneToRunning = this.mapper.writeValueAsString(snapshot(id, RunSnapshot.RUNNING, false, null));
		String unknownToFailed = this.mapper.writeValueAsString(snapshot(id, RunSnapshot.FAILED, false, "UNKNOWN：x"));

		assertThat(this.fake.redis.execute(plainScript, List.of(runKey, stateKey), resumeToFailed, "60000",
				RunSnapshot.FAILED, "resume")).as("resume + FAILED 必须拒绝").isEqualTo(0L);
		assertThat(this.fake.redis.execute(plainScript, List.of(runKey, stateKey), goneToRunning, "60000",
				RunSnapshot.RUNNING, "provider-gone")).as("provider-gone + RUNNING 必须拒绝").isEqualTo(0L);
		assertThat(this.fake.redis.execute(plainScript, List.of(runKey, stateKey), unknownToFailed, "60000",
				RunSnapshot.FAILED, "other")).as("未知意图必须拒绝").isEqualTo(0L);
		assertThat(this.fake.strings.get(runKey)).isEqualTo(before);
		assertThat(this.fake.strings.get(stateKey)).isEqualTo(beforeState);

		RedisScript<Long> fencedScript = (RedisScript<Long>) org.springframework.test.util.ReflectionTestUtils
			.getField(RunStore.class, "FENCED_TERMINAL_SET_SCRIPT");
		assertThat(this.fake.redis.execute(fencedScript, List.of(runKey, this.store.fenceKey(id), stateKey),
				resumeToFailed, "1", "60000", RunSnapshot.FAILED, "resume")).as("持租脚本同样核对意图与目标").isEqualTo(0L);
		assertThat(this.fake.redis.execute(fencedScript, List.of(runKey, this.store.fenceKey(id), stateKey),
				unknownToFailed, "1", "60000", RunSnapshot.FAILED, "other"))
			.as("无挂起状态的未知意图同样拒绝（持租脚本）").isEqualTo(0L);
		assertThat(this.fake.strings.get(runKey)).isEqualTo(before);
	}

	@Test
	void explicitIntentsRequireProtectedSuspendedSourceWithoutLease() {
		assertExplicitIntentSourceRefusals(false);
	}

	@Test
	void explicitIntentsRequireProtectedSuspendedSourceUnderLease() {
		assertExplicitIntentSourceRefusals(true);
	}

	private void assertExplicitIntentSourceRefusals(boolean fenced) {
		String id = "guard-explicit-source-" + (fenced ? "fenced" : "plain");
		String runKey = this.store.runKey(id);
		String stateKey = this.store.runStateKey(id);
		String fenceKey = this.store.fenceKey(id);
		LeaseService.Lease lease = fenced ? this.store.tryAcquireRunLease(id).orElseThrow() : null;
		try {
			String fenceBefore = this.fake.strings.get(fenceKey);
			for (String[] item : explicitIntentInvalidSources()) {
				String state = item[0];
				String raw = item[1];
				this.fake.strings.remove(runKey);
				this.fake.strings.remove(stateKey);
				if (state != null) {
					this.fake.strings.put(stateKey, state);
				}
				if (raw != null) {
					this.fake.strings.put(runKey, raw);
				}
				assertThat(this.store.isResumeRunningSavedUnlessCancelled(
						snapshot(id, RunSnapshot.RUNNING, false, null)))
					.as("显式 resume 不得越过非法源 case=" + item[2]).isFalse();
				assertThat(this.store.isProviderGoneFailedSavedUnlessCancelled(
						snapshot(id, RunSnapshot.FAILED, false, "PROVIDER_GONE：x")))
					.as("显式 provider-gone 不得越过非法源 case=" + item[2]).isFalse();
				assertThat(this.fake.strings.get(runKey)).as("快照不变 case=" + item[2]).isEqualTo(raw);
				assertThat(this.fake.strings.get(stateKey)).as("状态键不变 case=" + item[2]).isEqualTo(state);
				if (fenced) {
					assertThat(this.fake.strings.get(fenceKey)).as("fence 不变 case=" + item[2])
						.isEqualTo(fenceBefore);
				}
			}
		}
		finally {
			if (lease != null) {
				this.leases.isReleased(lease);
			}
		}
	}

	private static List<String[]> explicitIntentInvalidSources() {
		return List.of(
				new String[] { RunSnapshot.SUSPENDED, null, "missing-snapshot" },
				new String[] { RunSnapshot.SUSPENDED, "{bad", "bad-json" },
				new String[] { RunSnapshot.SUSPENDED, "[]", "top-array" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}", "empty-array" },
				new String[] { RunSnapshot.SUSPENDED, "{\"status\":\"SUSPENDED\"}", "missing-field" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}", "empty-object" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{\"a\":1}}", "non-empty-object" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":\"oops\"}", "scalar" },
				new String[] { RunSnapshot.RUNNING,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						"state-not-suspended" },
				new String[] { RunSnapshot.SUSPENDED,
						"{\"status\":\"RUNNING\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						"snapshot-not-suspended" },
				new String[] { null,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						"missing-state-key" });
	}

	@Test
	void inMemoryRefusedGuardedWriteDoesNotAdvanceHeldFence() {
		InMemoryRunStore memory = new InMemoryRunStore();
		String id = "guard-in-memory-fence-unadvanced";
		memory.seedHeldRunEpoch(id, 2L);
		memory.seedFence(id, 1L);
		memory.save(suspendedSnapshot(id, 1));
		assertThat(memory.fenceEpoch(id)).as("放行写推进 fence").isEqualTo(2L);

		memory.seedHeldRunEpoch(id, 3L);
		assertThat(memory.isStatusSavedUnlessCancelled(snapshot(id, RunSnapshot.DONE, false, null))).isFalse();
		assertThat(memory.fenceEpoch(id)).as("持租拒写不得推进 fence").isEqualTo(2L);
		assertThat(memory.get(id).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
	}

	@Test
	void inMemoryExplicitIntentsRequireProtectedSuspendedSource() {
		InMemoryRunStore memory = new InMemoryRunStore();
		String running = "guard-in-memory-explicit-running";
		memory.save(snapshot(running, RunSnapshot.RUNNING, false, null));
		assertThat(memory.isResumeRunningSavedUnlessCancelled(snapshot(running, RunSnapshot.RUNNING, false, null)))
			.as("RUNNING 源不是受保护挂起轮，显式 resume 拒绝").isFalse();
		assertThat(memory.isProviderGoneFailedSavedUnlessCancelled(
				snapshot(running, RunSnapshot.FAILED, false, "PROVIDER_GONE：x")))
			.as("RUNNING 源不是受保护挂起轮，显式 provider-gone 拒绝").isFalse();
		assertThat(memory.get(running).getStatus()).isEqualTo(RunSnapshot.RUNNING);

		String empty = "guard-in-memory-explicit-empty";
		memory.save(suspendedSnapshot(empty, 0));
		assertThat(memory.isResumeRunningSavedUnlessCancelled(snapshot(empty, RunSnapshot.RUNNING, false, null)))
			.as("SUSPENDED 但 inFlight 为空，显式 resume 拒绝").isFalse();
		assertThat(memory.isProviderGoneFailedSavedUnlessCancelled(
				snapshot(empty, RunSnapshot.FAILED, false, "PROVIDER_GONE：x")))
			.as("SUSPENDED 但 inFlight 为空，显式 provider-gone 拒绝").isFalse();

		String resumed = "guard-in-memory-explicit-resume";
		memory.save(suspendedSnapshot(resumed, 1));
		assertThat(memory.isResumeRunningSavedUnlessCancelled(snapshot(resumed, RunSnapshot.RUNNING, false, null)))
			.as("受保护挂起轮的显式 resume 放行").isTrue();
		String gone = "guard-in-memory-explicit-gone";
		memory.save(suspendedSnapshot(gone, 1));
		assertThat(memory.isProviderGoneFailedSavedUnlessCancelled(
				snapshot(gone, RunSnapshot.FAILED, false, "PROVIDER_GONE：x")))
			.as("受保护挂起轮的显式 provider-gone 放行").isTrue();
	}

	@Test
	void productionLuaScriptsExecuteExpectedShapeMatrixWhenLocalRedisAvailable() throws Exception {
		RedisTemp redis = RedisTemp.connectOrNull();
		if (redis == null) {
			org.junit.jupiter.api.Assumptions.assumeTrue(false,
					"local Redis 127.0.0.1:6379 unavailable; real Redis EVAL verification NOT_RUN");
			return;
		}
		try (redis) {
			RedisScript<Long> plain = (RedisScript<Long>) org.springframework.test.util.ReflectionTestUtils
				.getField(RunStore.class, "TERMINAL_SET_IF_NOT_CANCELLED_SCRIPT");
			RedisScript<Long> fenced = (RedisScript<Long>) org.springframework.test.util.ReflectionTestUtils
				.getField(RunStore.class, "FENCED_TERMINAL_SET_SCRIPT");
			String prefix = "g13:t2:final:" + java.util.UUID.randomUUID();
			verifyProductionLuaMatrix(redis, prefix + ":plain", false, plain);
			verifyProductionLuaMatrix(redis, prefix + ":fenced", true, fenced);
		}
	}

	private void verifyProductionLuaMatrix(RedisTemp redis, String prefix, boolean fenced, RedisScript<Long> script)
			throws Exception {
		List<String[]> cases = List.of(
				// case id, stateKey, snapshot, target, intent, expected result, expect fence set
				new String[] { "empty-array", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}", RunSnapshot.DONE, "", "1", "?" },
				new String[] { "empty-array-ws", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\": [ ] }", RunSnapshot.DONE, "", "1", "?" },
				new String[] { "absent-field", RunSnapshot.SUSPENDED, "{\"status\":\"SUSPENDED\"}", RunSnapshot.DONE,
						"", "1", "?" },
				new String[] { "non-empty-array", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}", RunSnapshot.DONE,
						"", "0", "?" },
				new String[] { "empty-object", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}", RunSnapshot.DONE, "", "0", "?" },
				new String[] { "top-array-empty", RunSnapshot.SUSPENDED, "[]", RunSnapshot.RUNNING, "", "0", "?" },
				new String[] { "top-array-elem", RunSnapshot.SUSPENDED, "[1]", RunSnapshot.RUNNING, "", "0", "?" },
				new String[] { "bad-json", RunSnapshot.SUSPENDED, "{bad", RunSnapshot.DONE, "", "0", "?" },
				new String[] { "trailing-garbage", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]} garbage", RunSnapshot.DONE, "", "0", "?" },
				new String[] { "duplicate-object-array", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{},\"inFlightToolCalls\":[]}", RunSnapshot.DONE,
						"", "0", "?" },
				new String[] { "duplicate-array-array", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[],\"inFlightToolCalls\":[]}",
						RunSnapshot.DONE, "", "0", "?" },
				new String[] { "null-field", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":null}", RunSnapshot.DONE, "", "0", "?" },
				new String[] { "resume-allowed", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "resume", "1", "?" },
				new String[] { "provider-gone-allowed", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.FAILED, "provider-gone", "1", "?" },
				new String[] { "unknown-intent-running", RunSnapshot.RUNNING, "{\"status\":\"RUNNING\"}",
						RunSnapshot.FAILED, "other", "0", "?" },
				new String[] { "explicit-resume-missing-snapshot", RunSnapshot.SUSPENDED, null,
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-provider-gone-missing-snapshot", RunSnapshot.SUSPENDED, null,
						RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-bad-json", RunSnapshot.SUSPENDED, "{bad",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-provider-gone-bad-json", RunSnapshot.SUSPENDED, "{bad",
						RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-empty-array", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}", RunSnapshot.RUNNING, "resume", "0",
						"?" },
				new String[] { "explicit-provider-gone-absent-field", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\"}", RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-empty-object", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{}}", RunSnapshot.RUNNING, "resume", "0",
						"?" },
				new String[] { "explicit-resume-non-empty-object", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":{\"a\":1}}", RunSnapshot.RUNNING,
						"resume", "0", "?" },
				new String[] { "explicit-provider-gone-scalar", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":\"oops\"}", RunSnapshot.FAILED,
						"provider-gone", "0", "?" },
				new String[] { "explicit-resume-state-not-suspended", RunSnapshot.RUNNING,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-provider-gone-state-not-suspended", RunSnapshot.RUNNING,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-snapshot-not-suspended", RunSnapshot.SUSPENDED,
						"{\"status\":\"RUNNING\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-provider-gone-snapshot-not-suspended", RunSnapshot.SUSPENDED,
						"{\"status\":\"RUNNING\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-missing-state", null,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-provider-gone-missing-state", null,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.FAILED, "provider-gone", "0", "?" },
				new String[] { "explicit-resume-top-array", RunSnapshot.SUSPENDED, "[]",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-resume-trailing-garbage", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]} garbage",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "explicit-resume-duplicate-empty", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}],"
								+ "\"inFlightToolCalls\":[]}",
						RunSnapshot.RUNNING, "resume", "0", "?" },
				new String[] { "tool-hop-allowed", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{\"toolCallId\":\"c2\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "1", "?", "[\"c1\",\"c2\"]" },
				new String[] { "tool-hop-old-id", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{\"toolCallId\":\"c2\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c-old\",\"c2\"]" },
				new String[] { "tool-hop-missing-id", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{\"toolCallId\":\"c2\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-extra-id", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{\"toolCallId\":\"c2\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\",\"c2\",\"c3\"]" },
				new String[] { "tool-hop-reordered", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{\"toolCallId\":\"c2\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c2\",\"c1\"]" },
				new String[] { "tool-hop-empty-expected", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[]" },
				new String[] { "tool-hop-missing-expected-arg", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?" },
				new String[] { "tool-hop-target-failed", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.FAILED, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-target-cancelled", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.CANCELLED, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-empty-inflight", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-state-not-suspended", RunSnapshot.RUNNING,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-cancelled-state", RunSnapshot.CANCELLED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\"]" },
				new String[] { "tool-hop-entry-missing-id", RunSnapshot.SUSPENDED,
						"{\"status\":\"SUSPENDED\",\"inFlightToolCalls\":[{\"toolCallId\":\"c1\"},{}]}",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\",\"c2\"]" },
				new String[] { "tool-hop-bad-json", RunSnapshot.SUSPENDED, "{bad",
						RunSnapshot.RUNNING, "tool-hop-settled", "0", "?", "[\"c1\"]" });
		for (String[] item : cases) {
			String caseId = item[0];
			String state = item[1];
			String snapshot = item[2];
			String target = item[3];
			String intent = item[4];
			String expected = item[5];
			String expectedToolCallIds = item.length > 7 ? item[7] : null;
			String runKey = prefix + ":" + caseId + ":run";
			String stateKey = prefix + ":" + caseId + ":state";
			String fenceKey = prefix + ":" + caseId + ":fence";
			String newJson = "{\"status\":\"" + target + "\",\"case\":\"" + caseId + "\"}";
			try {
				if (snapshot != null) {
					redis.set(runKey, snapshot);
				}
				if (state != null) {
					redis.set(stateKey, state);
				}
				List<String> scriptArgs = new ArrayList<>(fenced
						? List.of(newJson, "1", "60000", target, intent)
						: List.of(newJson, "60000", target, intent));
				if (expectedToolCallIds != null) {
					scriptArgs.add(expectedToolCallIds);
				}
				Long result = fenced
						? redis.evalLong(script.getScriptAsString(), List.of(runKey, fenceKey, stateKey), scriptArgs)
						: redis.evalLong(script.getScriptAsString(), List.of(runKey, stateKey), scriptArgs);
				assertThat(result).as("real Redis EVAL " + (fenced ? "fenced" : "plain") + " case=" + caseId)
					.isEqualTo(Long.parseLong(expected));
				if ("1".equals(expected)) {
					assertThat(redis.get(runKey)).as("allowed write persisted case=" + caseId).isEqualTo(newJson);
					assertThat(redis.get(stateKey)).as("state key updated case=" + caseId).isEqualTo(target);
					if (fenced) {
						assertThat(redis.get(fenceKey)).as("fence advanced case=" + caseId).isEqualTo("1");
					}
				}
				else {
					assertThat(redis.get(runKey)).as("refused write leaves snapshot intact case=" + caseId)
						.isEqualTo(snapshot);
					assertThat(redis.get(stateKey)).as("refused write leaves state intact case=" + caseId)
						.isEqualTo(state);
					if (fenced) {
						assertThat(redis.get(fenceKey)).as("refused write leaves fence untouched case=" + caseId)
							.isNull();
					}
				}
			}
			finally {
				redis.del(runKey, stateKey, fenceKey);
				assertThat(redis.exists(runKey, stateKey, fenceKey))
					.as("temporary keys removed case=" + caseId).isZero();
			}
		}
	}

	private static final class RedisTemp implements AutoCloseable {

		private final java.net.Socket socket;

		private final java.io.BufferedInputStream in;

		private final java.io.OutputStream out;

		private RedisTemp(java.net.Socket socket) throws Exception {
			this.socket = socket;
			this.in = new java.io.BufferedInputStream(socket.getInputStream());
			this.out = socket.getOutputStream();
		}

		static RedisTemp connectOrNull() {
			java.net.Socket socket = new java.net.Socket();
			try {
				socket.connect(new java.net.InetSocketAddress("127.0.0.1", 6379), 500);
				RedisTemp temp = new RedisTemp(socket);
				if (!"PONG".equals(temp.command("PING"))) {
					temp.close();
					return null;
				}
				return temp;
			}
			catch (Exception ex) {
				try {
					socket.close();
				}
				catch (Exception ignored) {
				}
				return null;
			}
		}

		private String command(String... parts) throws Exception {
			StringBuilder request = new StringBuilder("*").append(parts.length).append("\r\n");
			for (String part : parts) {
				byte[] bytes = part.getBytes(java.nio.charset.StandardCharsets.UTF_8);
				request.append('$').append(bytes.length).append("\r\n").append(part).append("\r\n");
			}
			this.out.write(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			this.out.flush();
			return readReply();
		}

		private String readReply() throws Exception {
			String line = readLine();
			char type = line.charAt(0);
			if (type == '+' || type == ':') {
				return line.substring(1);
			}
			if (type == '-') {
				throw new IllegalStateException("Redis error: " + line);
			}
			if (type == '$') {
				int length = Integer.parseInt(line.substring(1));
				if (length < 0) {
					return null;
				}
				byte[] bytes = this.in.readNBytes(length);
				readLine();
				return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
			}
			throw new IllegalStateException("Unsupported Redis reply: " + line);
		}

		private String readLine() throws Exception {
			StringBuilder line = new StringBuilder();
			while (true) {
				int b = this.in.read();
				if (b < 0) {
					throw new java.io.EOFException("Redis connection closed");
				}
				if (b == '\r') {
					int next = this.in.read();
					if (next == '\n') {
						return line.toString();
					}
					line.append('\r');
					if (next < 0) {
						throw new java.io.EOFException("Redis connection closed");
					}
					line.append((char) next);
				}
				else {
					line.append((char) b);
				}
			}
		}

		void set(String key, String value) throws Exception {
			this.command("SET", key, value, "PX", "60000");
		}

		String get(String key) throws Exception {
			return this.command("GET", key);
		}

		long exists(String... keys) throws Exception {
			String[] args = new String[keys.length + 1];
			args[0] = "EXISTS";
			System.arraycopy(keys, 0, args, 1, keys.length);
			return Long.parseLong(this.command(args));
		}

		void del(String... keys) throws Exception {
			String[] args = new String[keys.length + 1];
			args[0] = "DEL";
			System.arraycopy(keys, 0, args, 1, keys.length);
			this.command(args);
		}

		long evalLong(String script, List<String> keys, List<String> args) throws Exception {
			String[] argv = new String[3 + keys.size() + args.size()];
			argv[0] = "EVAL";
			argv[1] = script;
			argv[2] = String.valueOf(keys.size());
			int idx = 3;
			for (String key : keys) {
				argv[idx++] = key;
			}
			for (String arg : args) {
				argv[idx++] = arg;
			}
			return Long.parseLong(this.command(argv));
		}

		@Override
		public void close() throws Exception {
			this.socket.close();
		}

	}

	private static RunSnapshot toolHopSuspended(String runId, String... toolCallIds) {
		RunSnapshot snapshot = snapshot(runId, RunSnapshot.SUSPENDED, false, null);
		List<PendingToolCall> items = new ArrayList<>();
		for (String callId : toolCallIds) {
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId(callId);
			pending.setName("list_config_defs");
			pending.setKind(PendingToolCall.KIND_BACKEND);
			pending.setStatus(PendingToolCall.PENDING);
			items.add(pending);
		}
		snapshot.setInFlightToolCalls(items);
		return snapshot;
	}

	private static RunSnapshot suspendedSnapshot(String runId, int inFlight) {
		RunSnapshot snapshot = snapshot(runId, RunSnapshot.SUSPENDED, false, null);
		if (inFlight > 0) {
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId("call-" + runId);
			pending.setName("navigate_to");
			pending.setKind(PendingToolCall.KIND_FRONTEND);
			pending.setStatus(PendingToolCall.PENDING);
			snapshot.setInFlightToolCalls(List.of(pending));
		}
		return snapshot;
	}

	private static RunSnapshot snapshot(String runId, String status, boolean cancelled, String error) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId("session-" + runId);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setStatus(status);
		snapshot.setCancelled(cancelled);
		snapshot.setError(error);
		snapshot.setMessageJson(List.of());
		snapshot.setLanguage("ZH");
		return snapshot;
	}
}
