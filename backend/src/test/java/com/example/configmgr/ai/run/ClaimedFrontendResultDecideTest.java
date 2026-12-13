package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1（真实复测 FAIL 的根因）：前端工具 <b>claim WON</b> 之后，认领者交回结果必须能经
 * {@code DECIDE_PENDING} 的 claim-aware 分支落库。
 *
 * <p>旧实现把"已有认领"一律当成"已决"（证据判定包含 {@code claimedAtMs/claimedEpoch/executedBy}），
 * 于是 WON 的认领者回灌结果必然 {@code CONFLICT_CLAIMED} ⇒ 409 DUPLICATE、条目不动、run 不续跑
 * （真实 run {@code 64428cf2…}）。本类用<b>真实 {@link RunStore}</b> + 隔离 Redis 替身
 * （{@link FakeLeaseRedis}，不连 6379）覆盖：认领→结果、错误认领三元组零写入、重复结果/普通决策、
 * 未认领旧路径。
 */
class ClaimedFrontendResultDecideTest {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final long RUN_EPOCH = 5L;

	private static final String SESSION_ID = "session-claim-result";

	private static final String CALL_ID = "call-claim-result";

	private static final String TOKEN = "token-claimed";

	private static final String CLAIMANT = "tab-a";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private String runId;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.runId = TestRunIds.of(SESSION_ID, "claim-result-" + UUID.randomUUID());
		seedSuspendedRun(TOKEN);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void claimedFrontendResultWinsWithPreciseClaim() {
		claimWon();
		String claimBefore = claimValueOf();

		RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(this.runId, resultPending(),
				CLAIMANT, TOKEN);

		assertThat(applied.won()).as("认领者交回结果必须写赢").isTrue();
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(stored.getResultText()).isEqualTo("{\"ok\":true}");
		assertThat(stored.getOutcome()).isEqualTo(ToolOutcome.OK.wire());
		assertThat(stored.getResolvedAtMs()).isPositive();
		assertThat(stored.getClaimantId()).as("认领者保留（不自动解认领）").isEqualTo(CLAIMANT);
		assertThat(stored.getExecutionToken()).isEqualTo(TOKEN);
		assertThat(stored.getClaimedEpoch()).isEqualTo(RUN_EPOCH);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("decided guard 同槽落档")
			.startsWith(PendingToolCall.FRONTEND_RESULT + "|");
		assertThat(claimValueOf()).as("claim 值保留").isEqualTo(claimBefore);
	}

	@Test
	void wrongClaimantIsRejectedWithoutWrites() {
		claimWon();
		PendingToolCall pending = resultPending();
		String before = rawPending();

		RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(this.runId, pending, "tab-b", TOKEN);

		assertThat(applied.won()).isFalse();
		assertThat(rawPending()).as("错误认领者不得写 pending").isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("错误认领者不得写 decided").isNull();
	}

	@Test
	void wrongExecutionTokenIsRejectedWithoutWrites() {
		claimWon();
		PendingToolCall pending = resultPending();
		String before = rawPending();

		RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(this.runId, pending, CLAIMANT,
				"token-forged");

		assertThat(applied.won()).isFalse();
		assertThat(rawPending()).as("错误令牌不得写 pending").isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("错误令牌不得写 decided").isNull();
	}

	@Test
	void wrongClaimedEpochIsRejectedWithoutWrites() {
		claimWon();
		// 模拟"条目认领代次已被改写/陈旧"：stored claimedEpoch 与 claim 值里的 epoch 不再一致
		ObjectNode tampered = (ObjectNode) readPending();
		tampered.put("claimedEpoch", RUN_EPOCH + 1L);
		this.fake.redis.opsForHash()
			.put(this.store.pendingKey(this.runId), CALL_ID, tampered.toString());
		String before = rawPending();

		RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(this.runId, resultPending(),
				CLAIMANT, TOKEN);

		assertThat(applied.won()).isFalse();
		assertThat(rawPending()).as("代次不符不得写 pending").isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("代次不符不得写 decided").isNull();
	}

	@Test
	void secondClaimedResultIsRejected() {
		claimWon();
		RunStore.DecisionClaim first = this.store.tryApplyClaimedFrontendResult(this.runId, resultPending(),
				CLAIMANT, TOKEN);
		assertThat(first.won()).isTrue();
		String decided = this.store.decisionOf(this.runId, CALL_ID);

		PendingToolCall again = this.store.pending(this.runId, CALL_ID);
		again.setResultText("{\"ok\":false}");
		again.setResolvedAtMs(System.currentTimeMillis() + 1L);
		RunStore.DecisionClaim second = this.store.tryApplyClaimedFrontendResult(this.runId, again, CLAIMANT, TOKEN);

		assertThat(second.won()).as("重复结果必须拒绝").isFalse();
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("guard 不被二次改写").isEqualTo(decided);
		assertThat(this.store.pending(this.runId, CALL_ID).getResultText()).as("结果不被覆盖")
			.isEqualTo("{\"ok\":true}");
	}

	@Test
	void ordinaryDecisionAfterClaimIsRejected() {
		claimWon();
		PendingToolCall approved = this.store.pending(this.runId, CALL_ID);
		approved.setStatus(PendingToolCall.APPROVED);

		RunStore.DecisionClaim applied = this.store.tryApplyDecision(this.runId, approved);

		assertThat(applied.won()).as("已认领条目的人工审批仍按原证据保护拒绝").isFalse();
		assertThat(this.store.pending(this.runId, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
	}

	@Test
	void unclaimedFrontendResultKeepsLegacyPath() {
		// 实时路径：pending 有令牌但从未认领（无 claim 值、无认领字段）⇒ 旧 DECIDE 行为不变
		PendingToolCall pending = resultPending();

		RunStore.DecisionClaim applied = this.store.tryApplyDecision(this.runId, pending);

		assertThat(applied.won()).isTrue();
		assertThat(this.store.pending(this.runId, CALL_ID).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).startsWith(PendingToolCall.FRONTEND_RESULT + "|");
	}

	@Test
	void wrongRunOrToolCallIdIsRejectedWithoutWrites() {
		claimWon();
		String before = rawPending();
		String otherRun = TestRunIds.of(SESSION_ID, "claim-result-other");

		RunStore.DecisionClaim wrongRun = this.store.tryApplyClaimedFrontendResult(otherRun, resultPending(),
				CLAIMANT, TOKEN);
		PendingToolCall wrongTool = resultPending();
		wrongTool.setToolCallId("call-other");
		RunStore.DecisionClaim wrongToolClaim = this.store.tryApplyClaimedFrontendResult(this.runId, wrongTool,
				CLAIMANT, TOKEN);

		assertThat(wrongRun.won()).as("错 runId 必须拒绝").isFalse();
		assertThat(wrongToolClaim.won()).as("错 toolCallId 必须拒绝").isFalse();
		assertThat(rawPending()).as("错 run/tool 不得写原条目").isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
	}

	@Test
	void forgedClaimFieldsWithoutClaimLedgerAreRejected() {
		// N-2：pending 被塞入 claimedEpoch/claimantId/executionToken（形似已认领）但 claim 键没有账本
		ObjectNode forged = (ObjectNode) readPending();
		forged.put("claimedEpoch", RUN_EPOCH);
		forged.put("claimedAtMs", 1_000L);
		forged.put("claimantId", CLAIMANT);
		forged.put("executedBy", this.store.instanceId());
		this.fake.redis.opsForHash().put(this.store.pendingKey(this.runId), CALL_ID, forged.toString());
		String before = rawPending();

		RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(this.runId, resultPending(),
				CLAIMANT, TOKEN);

		assertThat(applied.won()).as("没有 claim 账本不得写赢（HGET ≠ claimValue）").isFalse();
		assertThat(rawPending()).isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
	}

	private void claimWon() {
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, CALL_ID, CLAIMANT,
				TOKEN);
		assertThat(claim.isWon()).as("fixture 前提：认领必须 WON（%s）", claim.outcome()).isTrue();
	}

	/** 认领者交回的完整结果条目：状态/结局/结果/时间由提交侧写入，认领字段来自认领落库。 */
	private PendingToolCall resultPending() {
		PendingToolCall pending = this.store.pending(this.runId, CALL_ID);
		pending.setStatus(PendingToolCall.FRONTEND_RESULT);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("{\"ok\":true}");
		pending.setResolvedAtMs(System.currentTimeMillis());
		return pending;
	}

	private void seedSuspendedRun(String token) {
		ObjectNode run = MAPPER.createObjectNode();
		run.put("runId", this.runId);
		run.put("sessionId", SESSION_ID);
		run.put("tenantId", 1L);
		run.put("userId", 101L);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("runEpoch", String.valueOf(RUN_EPOCH));
		// 替身只建模了 3 参 set（带 TTL）：2 参 set 不会被记录，认领脚本会读到 MISSING。
		this.fake.redis.opsForValue().set(this.store.runKey(this.runId), run.toString(),
				java.time.Duration.ofMinutes(30));

		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", CALL_ID);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"tasks\"}");
		pending.put("hitl", false);
		pending.put("req", true);
		pending.put("executionToken", token);
		pending.put("claimedAtMs", 0L);
		pending.put("claimedEpoch", 0L);
		pending.put("executed", false);
		this.fake.redis.opsForHash().put(this.store.pendingKey(this.runId), CALL_ID, pending.toString());
	}

	private Object readPending() {
		Object raw = this.fake.redis.opsForHash().get(this.store.pendingKey(this.runId), CALL_ID);
		try {
			return MAPPER.readTree(String.valueOf(raw));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String rawPending() {
		Object raw = this.fake.redis.opsForHash().get(this.store.pendingKey(this.runId), CALL_ID);
		return String.valueOf(raw);
	}

	private String claimValueOf() {
		Object raw = this.fake.redis.opsForHash().get(this.store.claimKey(this.runId), CALL_ID);
		return raw == null ? null : String.valueOf(raw);
	}

}
