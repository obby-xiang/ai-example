package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-10-20 用户裁决第 4 条的机器化落点：<b>run 级键滑动续期、无绝对上限</b>。
 *
 * <h2>锁的是什么（原 T3-8 用例的反向）</h2>
 * 原 {@code RunStoreTtlAbsoluteCapTest} 锁的是"续期不能突破 创建时刻 + session-ttl"，本用例锁的是
 * <b>它已退役</b>：
 * <ol>
 * <li>心跳（{@link RunStore#touchActivity}）续期<b>整额</b> session-ttl —— 一个"创建于 20 小时前"的轮
 * 照样被养满 24h（挂起等人的卡不会因为创建得早而被掐断）；</li>
 * <li>轮快照写入（{@link RunStore#save}）同样整额续期；</li>
 * <li>会话 TTL 默认 24h（6h → 24h）。</li>
 * </ol>
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
class RunStoreSlidingTtlTest {

	private final Map<String, String> strings = new HashMap<>();

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

	private final AiProperties properties = new AiProperties();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final RunStore store = new RunStore(this.redis, this.properties);

	/** run 级键按身份拼：续期/写口都必须处在显式身份作用域。 */
	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	RunStoreSlidingTtlTest() {
		when(this.redis.opsForValue()).thenReturn(this.valueOps);
		doAnswer(invocation -> {
			this.strings.put(invocation.getArgument(0), invocation.getArgument(1));
			return null;
		}).when(this.valueOps).set(anyString(), anyString(), any(Duration.class));
		when(this.valueOps.get(anyString())).thenAnswer(invocation -> this.strings.get(invocation.getArgument(0)));
		doAnswer(invocation -> {
			RedisScript<?> script = invocation.getArgument(0);
			if (script.getScriptAsString().contains("RENEW_SAME_SLOT")) {
				return null;
			}
			return 1L;
		}).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
	}

	@Test
	void sessionTtlDefaultIsTwentyFourHours() {
		assertThat(this.properties.getSessionTtl())
				.as("会话有效期 6h → 24h（裁决第 4 条）")
				.isEqualTo(Duration.ofHours(24));
	}

	@Test
	void heartbeatRenewsTheFullTtlEvenForAnOldRun() {
		String runId = TestRunIds.of("conv-slide-old", "old-heartbeat");
		// 创建于 20 小时前：旧逻辑（创建+6h 封顶）下这个键早该"不再续期"
		seedSnapshot(runId, System.currentTimeMillis() - Duration.ofHours(20).toMillis());

		this.store.touchActivity(runId);

		assertThat(capturedTtl(this.store.beatKey(runId)))
				.as("滑动续期：心跳把键重新养满内容 TTL（26h = 口子 24h + 2h）")
				.isEqualTo(Duration.ofHours(26));
	}

	@Test
	void savingAnOldSnapshotIsBoundedByRunDeadlineInsteadOfSessionTtl() {
		String runId = TestRunIds.of("conv-slide-old", "old-save");
		RunSnapshot snapshot = seedSnapshot(runId, System.currentTimeMillis() - Duration.ofHours(30).toMillis());

		this.store.save(snapshot);

		ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
		verify(this.redis).execute(
				org.mockito.ArgumentMatchers.argThat((RedisScript<?> script) -> script.getScriptAsString()
						.contains("TERMINAL_SET_IF_NOT_CANCELLED")),
				anyList(), args.capture());
		assertThat(args.getValue()[1])
				.as("run 记录运行期 TTL 只能到 runDeadline+5min；超过 1h 的旧轮落最小正 TTL")
				.isEqualTo(String.valueOf(1L));
	}

	@Test
	void pendingAndLedgerKeysFollowTheSameSlidingTtl() {
		String runId = TestRunIds.of("conv-slide-old", "old-pending");
		seedSnapshot(runId, System.currentTimeMillis() - Duration.ofHours(10).toMillis());
		when(this.redis.opsForHash()).thenReturn(mock(org.springframework.data.redis.core.HashOperations.class));
		when(this.redis.opsForList()).thenReturn(mock(org.springframework.data.redis.core.ListOperations.class));

		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-1");
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		this.store.putPending(runId, pending);
		this.store.appendLedger(runId, pending, "ok");

		ArgumentCaptor<Object[]> pendingArgs = ArgumentCaptor.forClass(Object[].class);
		verify(this.redis).execute(
				org.mockito.ArgumentMatchers.argThat((RedisScript<?> script) -> script.getScriptAsString()
						.contains("PENDING_PUT_CLAIM")),
				anyList(), pendingArgs.capture());
		assertThat(pendingArgs.getValue()[2]).isEqualTo(String.valueOf(Duration.ofHours(26).toMillis()));
		ArgumentCaptor<Duration> ledgerTtl = ArgumentCaptor.forClass(Duration.class);
		verify(this.redis).expire(org.mockito.ArgumentMatchers.eq(this.store.ledgerKey(runId)), ledgerTtl.capture());
		assertThat(ledgerTtl.getValue()).isEqualTo(Duration.ofHours(26));
	}

	@Test
	void suspensionHeartbeatRenewsPendingWhenSnapshotMissingButSkipsRunRecordFailClosed() {
		String runId = TestRunIds.of("conv-slide-renew", "suspended-renew");

		this.store.renewSuspensionTtl(runId);

		verify(this.redis, org.mockito.Mockito.never())
			.expire(org.mockito.ArgumentMatchers.eq(this.store.runKey(runId)), any(Duration.class));
		verify(this.redis, org.mockito.Mockito.never())
			.expire(org.mockito.ArgumentMatchers.eq(this.store.runStateKey(runId)), any(Duration.class));
		verify(this.redis).expire(this.store.pendingKey(runId), Duration.ofHours(26));
	}

	/**
	 * L-139：8 键心跳续期面必须<b>逐键隔离</b>。原实现首个键抛错即整面退出，排在后面的键全部不续期 ——
	 * 长挂起（&gt;24h）的卡会在 Redis 里过期，人点批准时"挂起态不存在"。
	 */
	@Test
	void oneFailedRenewalDoesNotStopTheRestAndIsCounted() {
		String runId = TestRunIds.of("conv-slide-renew-fail", "suspended-renew-failure");
		seedSnapshot(runId, System.currentTimeMillis());
		when(this.redis.expire(eq(this.store.pendingKey(runId)), any(Duration.class)))
			.thenThrow(new IllegalStateException("模拟单键 EXPIRE 失败"));
		long before = RedisDegradation.count(RedisDegradation.L139_RENEW_KEY);

		this.store.renewSuspensionTtl(runId);

		verify(this.redis).expire(org.mockito.ArgumentMatchers.eq(this.store.runKey(runId)),
			org.mockito.ArgumentMatchers.argThat(this.isWithinRunRecordTtl()));
		verify(this.redis).expire(org.mockito.ArgumentMatchers.eq(this.store.runStateKey(runId)),
			org.mockito.ArgumentMatchers.argThat(this.isWithinRunRecordTtl()));
		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_KEY))
			.as("单键失败必须计数（否则静默丢续期）")
			.isGreaterThan(before);
	}

	/** I-3：连接类失败立即收手，不逐个键等 2s；剩余键计为"未尝试"。 */
	@Test
	void connectionFailureStopsFurtherRenewalsAndCountsNotAttempted() {
		String runId = TestRunIds.of("conv-slide-conn", "suspended-connection-failure");
		seedSnapshot(runId, System.currentTimeMillis());
		when(this.redis.expire(eq(this.store.runKey(runId)), any(Duration.class)))
			.thenThrow(new RedisConnectionFailureException("模拟连接挂死"));
		long notAttemptedBefore = RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED);

		this.store.renewSuspensionTtl(runId);

		verify(this.redis).expire(org.mockito.ArgumentMatchers.eq(this.store.runKey(runId)),
			org.mockito.ArgumentMatchers.argThat(this.isWithinRunRecordTtl()));
		verify(this.redis, org.mockito.Mockito.never())
			.expire(this.store.pendingKey(runId), Duration.ofHours(26));
		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED) - notAttemptedBefore)
			.as("连接类失败后心跳面 3 键里首键失败、其余 2 键不尝试（不逐个等超时）")
			.isEqualTo(2L);
	}

	/** I-3 / Minor4：连接类异常被包装时也要沿 cause 链快速停止。 */
	@Test
	void wrappedConnectionFailureAlsoStopsFurtherRenewals() {
		String runId = TestRunIds.of("conv-slide-wrapped", "suspended-wrapped-connection-failure");
		seedSnapshot(runId, System.currentTimeMillis());
		when(this.redis.expire(eq(this.store.runKey(runId)), any(Duration.class)))
			.thenThrow(new RuntimeException("包装层", new RedisConnectionFailureException("连接挂死")));
		long before = RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED);

		this.store.renewSuspensionTtl(runId);

		verify(this.redis, org.mockito.Mockito.never())
			.expire(this.store.pendingKey(runId), Duration.ofHours(26));
		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED) - before).isEqualTo(2L);
	}

	/**
	 * 同槽脚本路径：心跳 8 键同 tag 合成一条脚本，脚本连接失败时<b>整组</b>都未尝试（8），
	 * 与逐键回退路径（首键失败后剩 7）区分开 —— 两者都不得静默丢续期。
	 */
	@Test
	void sameSlotBatchConnectionFailureCountsTheWholeGroupAsNotAttempted() {
		String runId = TestRunIds.of("conv-slide-same-slot", "suspended-same-slot-failure");
		seedSnapshot(runId, System.currentTimeMillis());
		when(this.redis.execute(any(RedisScript.class), anyList(), anyString()))
			.thenThrow(new RedisConnectionFailureException("模拟同槽脚本连接失败"));
		long before = RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED);

		this.store.renewSuspensionTtl(runId);

		assertThat(RedisDegradation.count(RedisDegradation.L139_RENEW_NOT_ATTEMPTED) - before)
			.as("脚本是一条命令，整组 3 键都未尝试").isEqualTo(3L);
		verify(this.redis, org.mockito.Mockito.never())
			.expire(this.store.runKey(runId), Duration.ofHours(26));
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private RunSnapshot seedSnapshot(String runId, long createdAtMs) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId("s-" + runId);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setCreatedAtMs(createdAtMs);
		try {
			this.strings.put(this.store.runKey(runId), com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
		return snapshot;
	}

	private Duration capturedTtl(String key) {
		ArgumentCaptor<Duration> captor = ArgumentCaptor.forClass(Duration.class);
		verify(this.valueOps).set(org.mockito.ArgumentMatchers.eq(key), anyString(), captor.capture());
		return captor.getValue();
	}

	private org.mockito.ArgumentMatcher<Duration> isWithinRunRecordTtl() {
		return duration -> duration != null
			&& duration.compareTo(Duration.ofMinutes(64)) >= 0
			&& duration.compareTo(Duration.ofMinutes(65)) <= 0;
	}
}
