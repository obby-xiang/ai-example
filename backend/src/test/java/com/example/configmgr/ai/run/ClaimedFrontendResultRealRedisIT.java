package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B1 合入前的<b>真 Redis Lua 证据</b>：在隔离实例（{@code test.redis.isolated.port}，禁 6379）上
 * 实跑修改后的 {@code CLAIM_FRONTEND_EXECUTION} 与 {@code DECIDE_PENDING} 脚本。
 *
 * <p>为什么单独一个 {@code *IT}：默认 {@code mvn test} 的 surefire 只收 {@code *Test}，本类默认不执行；
 * 只有显式给出隔离端口时才由 {@code -Dtest=...} 运行。没给端口 ⇒ 明确 NOT_RUN（{@link Assumptions#abort}，
 * 原因写进报告）；端口等于 6379 ⇒ 直接失败，绝不连共享实例。
 *
 * <p>负例（错误 claimant/token/epoch、重复结果）在本类里有真 Redis 版本，但<b>不依赖本类</b>：
 * 常驻的 {@link ClaimedFrontendResultDecideTest} 用隔离替身无条件覆盖同样负例，故"没有 Redis"
 * 不会把这些负例吞成 skipped。
 */
class ClaimedFrontendResultRealRedisIT {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final String HOST_PROPERTY = "test.redis.isolated.host";

	private static final String PORT_PROPERTY = "test.redis.isolated.port";

	private static final String DB_PROPERTY = "test.redis.isolated.db";

	private static final String FORBIDDEN_PORT = "6379";

	private static final long RUN_EPOCH = 5L;

	private static final String SESSION_ID = "session-real-claim";

	private static final String CALL_ID = "call-real-claim";

	private static final String TOKEN = "token-real-claim";

	private static final String CLAIMANT = "tab-real";

	private LettuceConnectionFactory factory;

	private StringRedisTemplate redis;

	private RunStore store;

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		String port = System.getProperty(PORT_PROPERTY);
		if (port == null || port.isBlank()) {
			Assumptions.abort("NOT_RUN: 未提供 -D" + PORT_PROPERTY + "（隔离 Redis 端口）；"
					+ "本类拒绝默认连 6379，也不在无隔离实例时伪造 PASS");
		}
		if (FORBIDDEN_PORT.equals(port.trim())) {
			throw new IllegalStateException("拒绝在共享 6379 上执行真实 Lua 证据（请用一次性隔离实例）");
		}
		this.identity = RequestContextUtils.useContext(1L, 101L);
		String host = System.getProperty(HOST_PROPERTY, "127.0.0.1");
		int db = Integer.parseInt(System.getProperty(DB_PROPERTY, "0"));
		RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(host, Integer.parseInt(port));
		configuration.setDatabase(db);
		this.factory = new LettuceConnectionFactory(configuration);
		this.factory.afterPropertiesSet();
		this.redis = new StringRedisTemplate(this.factory);
		this.redis.afterPropertiesSet();
		assertThat(this.redis.getConnectionFactory()).as("真实连接工厂").isNotNull();
		assertThat(this.redis.execute((org.springframework.data.redis.core.RedisCallback<String>) connection ->
				connection.ping())).as("隔离实例可达").isEqualTo("PONG");
		this.store = new RunStore(this.redis, this.properties);
	}

	@AfterEach
	void tearDown() {
		if (this.factory != null) {
			this.factory.destroy();
			this.factory = null;
		}
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void realClaimThenPreciseClaimedResultIsWrittenOnce() {
		String runId = newRunId();
		seedSuspendedRun(runId);
		try {
			RunStore.FrontendClaim claim = this.store.claimFrontendExecution(runId, RUN_EPOCH, CALL_ID, CLAIMANT,
					TOKEN);
			assertThat(claim.isWon()).as("真 CLAIM 脚本必须 WON（%s）", claim.outcome()).isTrue();
			assertThat(this.store.readUiSnapshotVersion(runId)).as("认领推进 uiver").isEqualTo(1L);

			RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(runId, resultPending(runId),
					CLAIMANT, TOKEN);

			assertThat(applied.won()).as("真 DECIDE 脚本必须写赢").isTrue();
			PendingToolCall stored = this.store.pending(runId, CALL_ID);
			assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
			assertThat(stored.getResultText()).isEqualTo("{\"ok\":true}");
			assertThat(stored.getOutcome()).isEqualTo(ToolOutcome.OK.wire());
			assertThat(stored.getClaimantId()).isEqualTo(CLAIMANT);
			assertThat(stored.getExecutionToken()).isEqualTo(TOKEN);
			assertThat(stored.getClaimedEpoch()).isEqualTo(RUN_EPOCH);
			assertThat(this.store.decisionOf(runId, CALL_ID)).startsWith(PendingToolCall.FRONTEND_RESULT + "|");
			assertThat(claimValue(runId)).as("claim 账本保留").isEqualTo(RUN_EPOCH + "|" + CLAIMANT + "|" + TOKEN);
		}
		finally {
			cleanup(runId);
		}
	}

	@Test
	void realDecideRejectsWrongClaimantTokenAndEpochWithoutWrites() {
		assertRejectedWithoutWrites("tab-other", TOKEN, 0L);
		assertRejectedWithoutWrites(CLAIMANT, "token-forged", 0L);
		assertRejectedWithoutWrites(CLAIMANT, TOKEN, RUN_EPOCH + 1L);
	}

	@Test
	void realDecideRejectsDuplicateResult() {
		String runId = newRunId();
		seedSuspendedRun(runId);
		try {
			assertThat(this.store.claimFrontendExecution(runId, RUN_EPOCH, CALL_ID, CLAIMANT, TOKEN).isWon())
				.isTrue();
			assertThat(this.store.tryApplyClaimedFrontendResult(runId, resultPending(runId), CLAIMANT, TOKEN).won())
				.isTrue();
			String decided = this.store.decisionOf(runId, CALL_ID);

			PendingToolCall again = this.store.pending(runId, CALL_ID);
			again.setResultText("{\"ok\":false}");
			again.setResolvedAtMs(System.currentTimeMillis() + 1L);
			RunStore.DecisionClaim second = this.store.tryApplyClaimedFrontendResult(runId, again, CLAIMANT, TOKEN);

			assertThat(second.won()).as("重复结果必须拒绝").isFalse();
			assertThat(this.store.decisionOf(runId, CALL_ID)).isEqualTo(decided);
			assertThat(this.store.pending(runId, CALL_ID).getResultText()).isEqualTo("{\"ok\":true}");
		}
		finally {
			cleanup(runId);
		}
	}

	private void assertRejectedWithoutWrites(String claimantId, String token, long epochBump) {
		String runId = newRunId();
		seedSuspendedRun(runId);
		try {
			assertThat(this.store.claimFrontendExecution(runId, RUN_EPOCH, CALL_ID, CLAIMANT, TOKEN).isWon())
				.isTrue();
			PendingToolCall pending = resultPending(runId);
			if (epochBump != 0L) {
				// 模拟条目认领代次被改写：脚本用 pending 的 epoch 与 claim 账本比对，必不一致。
				ObjectNode tampered = (ObjectNode) readPending(runId);
				tampered.put("claimedEpoch", epochBump);
				this.redis.opsForHash().put(this.store.pendingKey(runId), CALL_ID, tampered.toString());
				pending = this.store.pending(runId, CALL_ID);
				pending.setStatus(PendingToolCall.FRONTEND_RESULT);
				pending.setOutcome(ToolOutcome.OK.wire());
				pending.setResultText("{\"ok\":true}");
				pending.setResolvedAtMs(System.currentTimeMillis());
			}
			String before = rawPending(runId);

			RunStore.DecisionClaim applied = this.store.tryApplyClaimedFrontendResult(runId, pending, claimantId,
					token);

			assertThat(applied.won()).as("claimant=%s token=%s epoch=%s 必须拒绝", claimantId, token, epochBump)
				.isFalse();
			assertThat(rawPending(runId)).as("拒绝时 pending 零写入").isEqualTo(before);
			assertThat(this.store.decisionOf(runId, CALL_ID)).as("拒绝时 decided 零写入").isNull();
		}
		finally {
			cleanup(runId);
		}
	}

	private PendingToolCall resultPending(String runId) {
		PendingToolCall pending = this.store.pending(runId, CALL_ID);
		pending.setStatus(PendingToolCall.FRONTEND_RESULT);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("{\"ok\":true}");
		pending.setResolvedAtMs(System.currentTimeMillis());
		return pending;
	}

	private void seedSuspendedRun(String runId) {
		ObjectNode run = MAPPER.createObjectNode();
		run.put("runId", runId);
		run.put("sessionId", SESSION_ID);
		run.put("tenantId", 1L);
		run.put("userId", 101L);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("runEpoch", String.valueOf(RUN_EPOCH));
		this.redis.opsForValue().set(this.store.runKey(runId), run.toString());

		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", CALL_ID);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"tasks\"}");
		pending.put("hitl", false);
		pending.put("req", true);
		pending.put("executionToken", TOKEN);
		pending.put("claimedAtMs", 0L);
		pending.put("claimedEpoch", 0L);
		pending.put("executed", false);
		this.redis.opsForHash().put(this.store.pendingKey(runId), CALL_ID, pending.toString());
		this.redis.opsForValue().set(this.store.uiSnapshotVersionKey(runId), "0");
	}

	private ObjectNode readPending(String runId) {
		Object raw = this.redis.opsForHash().get(this.store.pendingKey(runId), CALL_ID);
		try {
			return (ObjectNode) MAPPER.readTree(String.valueOf(raw));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private String rawPending(String runId) {
		Object raw = this.redis.opsForHash().get(this.store.pendingKey(runId), CALL_ID);
		return String.valueOf(raw);
	}

	private String claimValue(String runId) {
		Object raw = this.redis.opsForHash().get(this.store.claimKey(runId), CALL_ID);
		return raw == null ? null : String.valueOf(raw);
	}

	private void cleanup(String runId) {
		List<String> keys = new ArrayList<>();
		keys.add(this.store.runKey(runId));
		keys.add(this.store.pendingKey(runId));
		keys.add(this.store.claimKey(runId));
		keys.add(this.store.decidedKey(runId));
		keys.add(this.store.uiSnapshotKey(runId));
		keys.add(this.store.uiSnapshotVersionKey(runId));
		keys.add(this.store.reqKey(runId));
		keys.add(this.store.fenceKey(runId));
		keys.add(CancellationRegistry.cancelKey(runId));
		this.redis.delete(keys);
	}

	private static String newRunId() {
		return TestRunIds.of(SESSION_ID, "claim-real-" + UUID.randomUUID());
	}

}
