package com.example.configmgr.ai.session;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>销毁完整性：记忆面的 staging 与写回竞态不得在 {@code complete=true} 之后留下残留</b>。
 *
 * <h2>缺陷形态</h2>
 * <ol>
 * <li><b>staging 键不在删除面内</b>：{@code chat:mem:staging:{<sid>}:<uuid>} 是在飞 {@code saveAll}
 * 的中间态（正常路径 RENAME 后消失，清理失败/进程中断时按 TTL 自清）。销毁只删 tagged + legacy +
 * 索引成员 ⇒ 只带 staging 的会话既报 {@code found=false} 又"complete=true 后残留"；</li>
 * <li><b>删除与写回交错</b>：销毁删完记忆后，一笔"入口守卫已通过"的 {@code saveAll} 仍可能把
 * staging RENAME 成 final。索引成员此时已被 SREM，{@code isConversationIndexed} 看不见这份残留 ——
 * 即"索引缺成员"不能当作"已删净"的证明。</li>
 * </ol>
 *
 * <h2>本批口径</h2>
 * 枚举阶段扫出本会话的 staging 键（与归档键同一 Cluster 安全扫描，精确前缀 + 只认本会话），
 * 删除阶段逐个单键 DEL，删完<b>复核</b> tagged / legacy / staging 是否真的都不在了；
 * 仍有残留 ⇒ {@code complete=false} + 可重试事实（pending 保留）。
 */
class AiSessionPurgeMemoryResidueTest {

	private static final String SESSION_A = "1001";

	private static final String SESSION_B = "1002";

	/** 本类统一身份 1:101 的键段（{@code tenantId:userId:}）。 */
	private static final String STAGING_SEGMENT = "1:101:";

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final SessionGate gate = mock(SessionGate.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final SessionPurgeGuard guard = new SessionPurgeGuard(this.fake.redis);

	private final SessionPurgePendingStore pendingStore = new SessionPurgePendingStore(this.fake.redis,
			this.properties);

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private RedisChatMemoryRepository memory;

	private AiSessionPurgeService service;

	/** 销毁是身份内的操作：键族按身份段处理。 */
	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.memory = new RedisChatMemoryRepository(this.fake.redis, this.codec, Duration.ofHours(24), this.guard);
		when(this.gate.currentRunId(anyString())).thenReturn(null);
		when(this.cancellations.keyFor(anyString())).thenAnswer(invocation -> "ai:cancel:" + invocation.getArgument(0));
		this.service = serviceWith(this.memory);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void stagingKeysOfThePurgedSessionAreDeletedAndReportCompleteOnlyAfterwards() {
		seedMemory(SESSION_A);
		seedStaging(SESSION_A, "inflight-a");
		seedStaging(SESSION_B, "inflight-b");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("staging 清干净了才允许 complete").isTrue();
		assertThat(this.fake.lists).as("本会话的 staging 键必须删除（否则 RENAME 一落地就是残留）")
			.doesNotContainKey(stagingKey(SESSION_A, "inflight-a"));
		assertThat(this.fake.lists).as("他会话的 staging 键一个字节都不许动")
			.containsKey(stagingKey(SESSION_B, "inflight-b"));
	}

	@Test
	void stagingOnlySessionIsFoundAndClearedInsteadOfReportedCompleteWithResidue() {
		// 只带 staging 的会话：索引里没有成员（SADD 失败/尚未 RENAME 完成），tagged/legacy 都不存在。
		seedStaging(SESSION_A, "orphan");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.found()).as("只在 staging 上存在的会话也必须算 found").isTrue();
		assertThat(this.fake.lists).as("staging 残留必须删掉").doesNotContainKey(stagingKey(SESSION_A, "orphan"));
		assertThat(result.complete()).isTrue();
		assertThat(result.memory().deleted()).isTrue();
	}

	@Test
	void writeBackLandingAfterTheMemoryDeletionIsNotReportedAsComplete() {
		seedMemory(SESSION_A);
		List<String> lateWriteBack = this.codec
			.serializeAll(List.of(new org.springframework.ai.chat.messages.UserMessage("迟到写回")));
		// 在飞轮次的写回：入口守卫检查在销毁装守卫之前就通过了，于是它的 RENAME 落在销毁 DEL 之后
		// （索引成员此刻已被 SREM —— 只凭索引根本看不见这份残留）。
		this.memory = new RedisChatMemoryRepository(this.fake.redis, this.codec, Duration.ofHours(24), this.guard) {

			@Override
			public void deleteByConversationId(String conversationId) {
				super.deleteByConversationId(conversationId);
				AiSessionPurgeMemoryResidueTest.this.fake.lists.put(keyFor(SESSION_A),
						new CopyOnWriteArrayList<>(lateWriteBack));
			}

		};
		this.service = serviceWith(this.memory);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("删除后又出现记忆残留 ⇒ 不得报 complete").isFalse();
		assertThat(result.memory().deleted()).as("记忆面未删净").isFalse();
		assertThat(result.errors()).as("残留必须如实列出（可重试）").anyMatch(error -> error.startsWith("memory"));
		assertThat(this.fake.strings).as("pending 保留 ⇒ 由调度补删").containsKey(
				SessionPurgeGuard.PENDING_PREFIX + STAGING_SEGMENT + SESSION_A);
	}

	/**
	 * 严格 sessionId 边界：glob 元字符/反斜杠不再作为合法会话号，必须在任何删除之前拒绝。
	 */
	@Test
	void invalidSessionIdWithGlobMetacharactersIsRejectedBeforeDeletion() {
		String bracket = "a[b";
		String backslash = "a\\b";
		seedStaging(bracket, "inflight-bracket");
		seedStaging(backslash, "inflight-backslash");

		assertThatThrownBy(() -> this.service.purge(bracket, "test"))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> this.service.purge(backslash, "test"))
			.isInstanceOf(IllegalArgumentException.class);

		assertThat(this.fake.lists).as("非法号不得删除任何 staging 键")
			.containsKey(stagingKey(bracket, "inflight-bracket"))
			.containsKey(stagingKey(backslash, "inflight-backslash"));
	}

	/**
	 * <b>I3（review）：删后复核的判活读失败不得被当成"没有残留"</b>。
	 *
	 * <p>复核（{@code HASKEY} 数据键）抛错时 {@code memory.deleted} 必须为假（"查不出来"≠"确认删净"），
	 * 且 {@code complete=false}（可重试）。旧实现把异常吞成空列表，于是 deleted=true。
	 */
	@Test
	void residueScanFailureIsNotTreatedAsDeleted() {
		seedMemory(SESSION_A);
		// 枚举阶段必须成功（否则按"枚举失败不半删"中止）⇒ 删除完成后才打开判活读故障。
		this.memory = new RedisChatMemoryRepository(this.fake.redis, this.codec, Duration.ofHours(24), this.guard) {

			@Override
			public void deleteByConversationId(String conversationId) {
				super.deleteByConversationId(conversationId);
				AiSessionPurgeMemoryResidueTest.this.fake.failHasKey = true;
			}

		};
		this.service = serviceWith(this.memory);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		this.fake.failHasKey = false;
		assertThat(result.complete()).as("复核不可知 ⇒ 不得报 complete").isFalse();
		assertThat(result.memory().deleted()).as("复核不可知 ≠ 已删净").isFalse();
		assertThat(result.errors()).anyMatch(error -> error.startsWith("memory"));
	}

	/**
	 * <b>I4（review）：真正构造"索引缺成员 + 数据还在"的掩膜形态</b>。
	 *
	 * <p>旧用例只证明"按 sessionId 删、不依赖索引"（改前就绿）。这里让删除本身<b>没删到</b>
	 * （模拟键形变化/迁移期残留），而记忆索引里<b>从来就没有这个会话的成员</b>：
	 * {@code removedFromIndex=true} 会把"数据还在"掩盖过去 —— 只有"删后复核数据键"能揭穿它。
	 */
	@Test
	void missingIndexMemberCannotMaskResidualMemoryData() {
		seedMemory(SESSION_A);
		this.fake.sets.remove("chat:mem:__ids__");
		this.memory = new RedisChatMemoryRepository(this.fake.redis, this.codec, Duration.ofHours(24), this.guard) {

			@Override
			public void deleteByConversationId(String conversationId) {
				// 模拟"删口没命中真键"（迁移期键形/键族变更）：数据键原样留下。
			}

		};
		this.service = serviceWith(this.memory);

		try (com.example.configmgr.common.TestLogCapture logs =
				com.example.configmgr.common.TestLogCapture.attachTo(AiSessionPurgeService.class)) {
			AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

			// 索引结论（旧 removedFromIndex）不再作为“已删净”的依据：数据键残留必须由 memory.deleted=false 如实暴露。
			assertThat(this.fake.lists).as("数据键确实还在").containsKey(this.memory.keyFor(SESSION_A));
			assertThat(result.memory().deleted()).as("I4：不得用索引结论掩盖'数据还在'").isFalse();
			assertThat(result.complete()).as("有残留 ⇒ complete=false（可重试）").isFalse();
			assertThat(result.errors()).as("残留必须如实列出").anyMatch(error -> error.startsWith("memory"));
			assertThat(logs.messages(ch.qos.logback.classic.Level.WARN))
				.anyMatch(message -> message.contains("memory residue remains after deletion")
					&& message.contains("sessionId=" + SESSION_A)
					&& message.contains("residueCount=1"));
		}
	}

	@Test
	void stagingIndexOverLimitAbortsEnumerationBeforeDeletingMemoryOrDiscoveredKeys() {
		seedMemory(SESSION_A);
		seedStaging(SESSION_A, "inflight-a");
		java.util.Set<String> tokens = this.fake.sets.computeIfAbsent(stagingIndexKey(SESSION_A),
				ignored -> new java.util.LinkedHashSet<>());
		for (int i = 0; i < 1024; i++) {
			tokens.add("overflow-" + i);
		}
		clearInvocations(this.fake.setOps, this.fake.redis);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.phase()).as("staging 索引超限属于枚举失败").isEqualTo("enumerate");
		assertThat(result.complete()).isFalse();
		assertThat(this.fake.nativeSetScanKeys).containsOnly(stagingIndexKey(SESSION_A));
		assertThat(this.fake.nativeSetScanCalls.get()).isEqualTo(1);
		verify(this.fake.setOps, never()).members(anyString());
		assertThat(this.fake.strings).as("pending 台账必须保留以便重试")
			.containsKey(SessionPurgePendingStore.PENDING_PREFIX + STAGING_SEGMENT + SESSION_A);
		assertThat(this.fake.lists).as("枚举失败不得删除任何已发现键")
			.containsKeys(this.memory.keyFor(SESSION_A), stagingKey(SESSION_A, "inflight-a"));
		assertThat(this.fake.sets).containsKey(stagingIndexKey(SESSION_A));
		assertThat(this.fake.deleted).doesNotContain(this.memory.keyFor(SESSION_A),
				stagingKey(SESSION_A, "inflight-a"));
	}

	@Test
	void stagingIndexReadFailureAbortsEnumerationBeforeDeletingMemoryOrDiscoveredKeys() {
		seedMemory(SESSION_A);
		seedStaging(SESSION_A, "inflight-a");
		this.fake.failNativeSetScan = new IllegalStateException("staging index down");
		clearInvocations(this.fake.setOps, this.fake.redis);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.phase()).as("staging 索引读取失败属于枚举失败").isEqualTo("enumerate");
		assertThat(result.complete()).isFalse();
		assertThat(this.fake.nativeSetScanKeys).containsOnly(stagingIndexKey(SESSION_A));
		verify(this.fake.setOps, never()).members(anyString());
		assertThat(this.fake.strings).as("pending 台账必须保留以便重试")
			.containsKey(SessionPurgePendingStore.PENDING_PREFIX + STAGING_SEGMENT + SESSION_A);
		assertThat(this.fake.lists).as("枚举失败不得删除任何已发现键")
			.containsKeys(this.memory.keyFor(SESSION_A), stagingKey(SESSION_A, "inflight-a"));
		assertThat(this.fake.sets).containsKey(stagingIndexKey(SESSION_A));
		assertThat(this.fake.deleted).doesNotContain(this.memory.keyFor(SESSION_A),
				stagingKey(SESSION_A, "inflight-a"));
	}

	@Test
	void memoryVerifyStagingReReadFailureKeepsKnownFalseDeletedFalseAndPendingRetryable() {
		seedStaging(SESSION_A, "inflight-a");
		String purgeId = "purge-verify-staging-read-failure";
		long now = System.currentTimeMillis();
		this.pendingStore.register(RequestContextUtils.require(), SESSION_A, purgeId, "test", now);
		long verifyAt = now + 60_000L;
		SessionPurgePendingStore.Execution execution = this.pendingStore
			.acquire(SESSION_A, purgeId, "test", now, 60_000L).execution();
		assertThat(execution).isNotNull();
		assertThat(this.pendingStore.isVerifyScheduled(execution, verifyAt)).isTrue();
		this.guard.arm(SESSION_A, purgeId + "|test", Duration.ofHours(2));
		this.fake.failNativeSetScan = new IllegalStateException("staging index down");
		clearInvocations(this.fake.setOps, this.fake.redis);

		AiSessionPurgeService.MemoryVerify verify = this.service.verifyMemoryOnly(SESSION_A, purgeId);

		assertThat(verify).isNotNull();
		assertThat(verify.verified()).as("staging 索引重读失败不得冒充已删净").isFalse();
		assertThat(verify.errors()).as("如实记录 staging 索引读取失败")
			.anyMatch(error -> error.contains("staging 索引读取失败"));
		assertThat(this.fake.nativeSetScanKeys).containsOnly(stagingIndexKey(SESSION_A));
		verify(this.fake.setOps, never()).members(anyString());
		assertThat(this.fake.lists).as("读不出索引就无法确认/删除 staging，键必须保留")
			.containsKey(stagingKey(SESSION_A, "inflight-a"));
		assertThat(this.fake.sets).containsKey(stagingIndexKey(SESSION_A));
		SessionPurgePendingStore.Pending pending = this.pendingStore.current(SESSION_A);
		assertThat(pending).as("pending 保留以供重试").isNotNull();
		assertThat(pending.verifyAtMs()).as("复核态保留 verifyAtMs").isNotNull();
		assertThat(this.guard.isArmed(SESSION_A)).as("守卫保留，不解除").isTrue();
	}

	private AiSessionPurgeService serviceWith(RedisChatMemoryRepository repository) {
		return new AiSessionPurgeService(this.fake.redis, this.store, this.gate, this.cancellations, repository,
				this.guard, this.pendingStore, this.properties);
	}

	private void seedMemory(String sessionId) {
		this.fake.lists.put(this.memory.keyFor(sessionId), new CopyOnWriteArrayList<>(
				this.codec.serializeAll(List.of(new org.springframework.ai.chat.messages.UserMessage("hi")))));
	}

	private void seedStaging(String sessionId, String token) {
		this.fake.lists.put(stagingKey(sessionId, token), new CopyOnWriteArrayList<>(List.of("{}")));
		// 当前发现面 = 会话精确的 staging 索引 SET（不再 SCAN 前缀）；枚举只认索引里的 token。
		this.fake.sets.computeIfAbsent(stagingIndexKey(sessionId),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet())
			.add(token);
	}

	/** staging 键形（{@code chat:mem:staging:<t>:<u>:{<sid>}:<uuid>}；身份段来自当前作用域）。 */
	private static String stagingKey(String sessionId, String token) {
		return "chat:mem:staging:" + STAGING_SEGMENT + "{" + sessionId + "}:" + token;
	}

	/** staging 索引键（{@code chat:mem:staging:idx:<t>:<u>:{<sid>}}）。 */
	private static String stagingIndexKey(String sessionId) {
		return "chat:mem:staging:idx:" + STAGING_SEGMENT + "{" + sessionId + "}";
	}

}
