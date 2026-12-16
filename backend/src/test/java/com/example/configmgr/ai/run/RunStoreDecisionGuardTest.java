package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双决策原子化设施（B23L1 批②a / 方案第 6 条）：{@code ai:decided:<runId>}
 * （field=toolCallId，value={@code <status>|<atMs>|<instanceId>}，{@code HSETNX} 首写者胜）。
 *
 * <p>本批<b>只建设施</b>：{@code RunStore.tryRecordDecision} 是"抢决策"的原子口，
 * ConfirmGate 侧的接入归批②b。语义分两层：
 * <ul>
 * <li><b>guard</b>：同一条目全集群只有一次决策能抢到（D1/D2）；</li>
 * <li><b>WAL</b>：决策结论先落 decided 再改条目 —— 若进程死在两步之间，读侧可据 decided
 *     把"PENDING 条目 + 已落定的结论"收敛成已决（D5）。</li>
 * </ul>
 */
class RunStoreDecisionGuardTest {

	private static final com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable IDENTITY =
			com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);

	@org.junit.jupiter.api.AfterAll
	static void clearIdentity() {
		IDENTITY.close();
	}

	private static final String RUN_ID = "run-decided";

	private static final String CALL_ID = "call-1";

	private static final String DECIDED_KEY = RunStore.runScopedKey(RunStore.DECIDED_PREFIX, RUN_ID);

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-a");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.lease);

	@BeforeEach
	void seedWaitingEntry() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		this.store.putPending(RUN_ID, pending);
	}

	/** D1：首写抢到，值 = {@code <status>|<atMs>|<instanceId>}。 */
	@Test
	void firstDecisionWinsTheGuard() {
		RunStore.DecisionClaim claim = this.store.tryRecordDecision(RUN_ID, CALL_ID, PendingToolCall.APPROVED);

		assertThat(claim.won()).as("首写抢到").isTrue();
		assertThat(claim.recorded()).matches("APPROVED\\|\\d+\\|inst-a");
		assertThat(this.fake.table(DECIDED_KEY).get(CALL_ID)).as("guard 落库（WAL）").startsWith("APPROVED|")
				.endsWith("|inst-a");
	}

	/** D2：二写拿不到，返回现值（且不覆盖首写者）。 */
	@Test
	void secondDecisionSeesTheWinner() {
		RunStore.DecisionClaim first = this.store.tryRecordDecision(RUN_ID, CALL_ID, PendingToolCall.APPROVED);

		RunStore.DecisionClaim second = this.store.tryRecordDecision(RUN_ID, CALL_ID, PendingToolCall.REJECTED);

		assertThat(second.won()).as("二写抢不到").isFalse();
		assertThat(second.recorded()).as("返回的是首写者的现值").isEqualTo(first.recorded());
		assertThat(this.fake.table(DECIDED_KEY).get(CALL_ID)).as("首写者胜：条目不得被覆盖")
				.isEqualTo(first.recorded());
	}

	/**
	 * WAL 读侧收敛的时间戳解析：guard 值兼容三段式 {@code status|atMs|instanceId}、两段式
	 * {@code status|atMs} 与裸 {@code status}。
	 *
	 * <p>两段式（旧写者/灰度期形态）必须同时恢复状态与 {@code resolvedAtMs}；裸状态只恢复状态，
	 * 时间缺省（不得因缺段而抛错或丢状态）。
	 */
	@Test
	void twoPartAndBareDecisionMarkersConvergeWithoutLosingStatus() {
		long atMs = 1_726_000_123_456L;
		this.fake.table(DECIDED_KEY).put(CALL_ID, PendingToolCall.REJECTED + "|" + atMs);

		PendingToolCall twoPart = this.store.pending(RUN_ID, CALL_ID);

		assertThat(twoPart.getStatus()).as("两段式：状态收敛").isEqualTo(PendingToolCall.REJECTED);
		assertThat(twoPart.getCode()).as("guard 收敛为 REJECTED 时显式写 REJECTED code")
			.isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_REJECTED);
		assertThat(twoPart.getResolvedAtMs()).as("两段式：结算时刻不丢").isEqualTo(atMs);

		String bareCallId = "call-bare";
		PendingToolCall bareEntry = new PendingToolCall();
		bareEntry.setToolCallId(bareCallId);
		bareEntry.setName("start_import");
		bareEntry.setKind(PendingToolCall.KIND_CONFIRM);
		this.store.putPending(RUN_ID, bareEntry);
		this.fake.table(DECIDED_KEY).put(bareCallId, PendingToolCall.CANCELLED);

		PendingToolCall bare = this.store.pending(RUN_ID, bareCallId);

		assertThat(bare.getStatus()).as("裸状态：状态收敛").isEqualTo(PendingToolCall.CANCELLED);
		assertThat(bare.getResolvedAtMs()).as("裸状态：时间缺省").isZero();
	}

	/**
	 * 空/非数字时间戳是"坏值/旧形态"，只缺时间：已成立的状态照常合并，
	 * {@code resolvedAtMs} 保持缺省，读侧不得因此抛错。
	 *
	 * <p>空段（{@code REJECTED|}）与非数字段（{@code CANCELLED|not-a-number|inst-b}）是本方法覆盖的两个值。
	 */
	@Test
	void emptyOrNonNumericTimestampKeepsMergedStatusAndLeavesTimeUnset() {
		this.fake.table(DECIDED_KEY).put(CALL_ID, PendingToolCall.REJECTED + "|");

		PendingToolCall emptyTime = this.store.pending(RUN_ID, CALL_ID);

		assertThat(emptyTime.getStatus()).as("空时间戳：状态照常合并").isEqualTo(PendingToolCall.REJECTED);
		assertThat(emptyTime.getCode()).as("guard 收敛为 REJECTED 时显式写 REJECTED code")
			.isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_REJECTED);
		assertThat(emptyTime.getResolvedAtMs()).as("空时间戳：时间缺省（且读取未抛错）").isZero();

		String nonNumericCallId = "call-non-numeric";
		PendingToolCall nonNumericEntry = new PendingToolCall();
		nonNumericEntry.setToolCallId(nonNumericCallId);
		nonNumericEntry.setName("start_import");
		nonNumericEntry.setKind(PendingToolCall.KIND_CONFIRM);
		this.store.putPending(RUN_ID, nonNumericEntry);
		this.fake.table(DECIDED_KEY).put(nonNumericCallId, PendingToolCall.CANCELLED + "|not-a-number|inst-b");

		PendingToolCall nonNumeric = this.store.pending(RUN_ID, nonNumericCallId);

		assertThat(nonNumeric.getStatus()).as("非数字时间戳：状态照常合并").isEqualTo(PendingToolCall.CANCELLED);
		assertThat(nonNumeric.getResolvedAtMs()).as("非数字时间戳：时间缺省（且读取未抛错）").isZero();
	}

	/** 时间戳边界：仅正十进制 long 才恢复；空白/溢出/零/负值/非数字都只保留结论。 */
	@Test
	void timestampBoundariesKeepMergedStatusAndLeaveTimeUnsetOrParsedExactly() {
		int index = 0;
		for (String atMs : new String[] { "0", "-1", " 123", "123 ", "9223372036854775808",
				"not-a-number", "" }) {
			String callId = "call-bad-" + index++;
			PendingToolCall entry = new PendingToolCall();
			entry.setToolCallId(callId);
			entry.setName("start_import");
			entry.setKind(PendingToolCall.KIND_CONFIRM);
			this.store.putPending(RUN_ID, entry);
			this.fake.table(DECIDED_KEY).put(callId, PendingToolCall.REJECTED + "|" + atMs + "|inst-b");

			PendingToolCall merged = this.store.pending(RUN_ID, callId);

			assertThat(merged.getStatus()).as("atMs=%s", atMs).isEqualTo(PendingToolCall.REJECTED);
			assertThat(merged.getResolvedAtMs()).as("atMs=%s", atMs).isZero();
		}

		String plusCallId = "call-plus";
		PendingToolCall plusEntry = new PendingToolCall();
		plusEntry.setToolCallId(plusCallId);
		plusEntry.setName("start_import");
		plusEntry.setKind(PendingToolCall.KIND_CONFIRM);
		this.store.putPending(RUN_ID, plusEntry);
		this.fake.table(DECIDED_KEY).put(plusCallId, PendingToolCall.REJECTED + "|+12|inst-b");
		assertThat(this.store.pending(RUN_ID, plusCallId).getResolvedAtMs())
			.as("Long.parseLong/NumberUtils accept leading plus").isEqualTo(12L);
	}

	/** D5：WAL —— guard 已写、条目仍 PENDING 时，读侧可据 guard 收敛出结论。 */
	@Test
	void guardCarriesTheConclusionEvenWhenTheEntryIsStillPending() {
		this.store.tryRecordDecision(RUN_ID, CALL_ID, PendingToolCall.APPROVED);

		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).as("条目还没改（模拟进程死在两步之间）")
				.isEqualTo(PendingToolCall.PENDING);
		assertThat(this.store.decisionOf(RUN_ID, CALL_ID)).as("guard 原文可读").startsWith("APPROVED|");
		assertThat(this.store.decidedStatus(RUN_ID, CALL_ID)).as("读侧据 guard 收敛出结论")
				.isEqualTo(PendingToolCall.APPROVED);
		assertThat(this.store.decidedStatus(RUN_ID, "call-unknown")).as("没有 guard ⇒ null").isNull();
	}

}
