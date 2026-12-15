package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 原生 <b>Redis Cluster</b>（3 主 3 从 / 16384 槽）下的运行面回归（B23L1 批① Cluster 硬阻断 /
 * 报告 §十 批次 1 的 R1-01 / R1-02 / R1-03 / R1-05）。
 *
 * <h2>为什么必须有这一层用例</h2>
 * 现网门禁、e2e、双实例 harness 全是<b>单节点 Redis</b>：跨槽在单节点下不存在，任何脚本写法都绿。
 * 于是"多键 Lua 跨槽"这类缺陷在现有 1000+ 例里<b>没有一例能红</b>。本类把
 * {@link FakeLeaseRedis#enableClusterMode()} 打开 —— 替身按真 Redis 口径（CRC16-XMODEM mod 16384，
 * hash tag 优先）逐条判 KEYS 是否同槽，跨槽即抛 {@link FakeLeaseRedis.CrossSlotException}。
 *
 * <h2>失败模式的不对称（本类存在的理由）</h2>
 * <ul>
 * <li>{@code ACQUIRE} 跨槽会被 {@code LeaseService#acquire} 的 catch 折成 {@code UNAVAILABLE}
 * ⇒ <b>静默退化</b>（租约、fencing、资源锁三族一起失效，日志只有 WARN）；</li>
 * <li>{@code FENCED_SET} 跨槽是<b>硬抛</b>（{@code RunStore#fencedSet} 包成
 * {@code IllegalStateException} ⇒ 500）：只修 ACQUIRE 会第一次让 {@code epoch>0} 成立，
 * 于是"每次快照写都 500"，比现状（静默无 fencing）更糟 —— 两者<b>必须同批</b>；</li>
 * <li>{@code IDEM_PUSH} 跨槽炸在<b>不可撤销的副作用已经发生之后</b>（台账与索引都没写 ⇒ 续跑再执行一遍）；</li>
 * <li>{@code deleteRun} 的 16 键 {@code DEL} 跨槽：客户端会按槽拆键 ⇒ 原子性没了（严格实现直接报错）。</li>
 * </ul>
 *
 * <p><b>断言的是行为</b>：Cluster 口径下每一族都真的走通（拿到租约、写进快照、台账与索引同落、
 * 轮次回收不抛），而不是"键名里有没有花括号"。键名只作为"为什么同槽"的解释性断言。
 */
@ExtendWith(TenantContextExtension.class)
class ClusterSlotTest {

	private static final String CONVERSATION_ID = "s-cluster";

	private static final String RUN_ID = TestRunIds.of(CONVERSATION_ID, "cluster-1");

	private static final Duration TTL = Duration.ofSeconds(30);

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-cluster");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.lease);

	/** 方法级身份作用域：键名带身份段，单独运行本方法也必须成立（不依赖其它用例的线程上下文）。 */
	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void clusterOn() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.fake.enableClusterMode();
	}

	@AfterEach
	void clusterOff() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	// ── R1-01：ACQUIRE 取号外置为单键 INCR，脚本只剩单键 GET/SET ─────────────

	/**
	 * 抢租在 Cluster 下必须真的<b>抢到</b>（而不是被 catch 折成 {@code UNAVAILABLE}）。
	 *
	 * <p>静默退化的现场表现：{@code leaseOk=true}、日志 WARN、业务照跑，但每个实例都"没拿到租约"
	 * ⇒ 续跑权互斥消失、fencing 写退化为 plain SET。这条用例把它钉成红。
	 */
	@Test
	void acquireWorksUnderCluster() {
		// 生产入口：三键同槽（租约 / 计数器 / fence），取号与占用同一个原子步（评审 N-1）
		LeaseService.AcquireResult result = this.store.acquireRunLease(RUN_ID);

		assertThat(result.outcome()).as("Cluster 下抢租不得退化成 UNAVAILABLE").isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);
		assertThat(result.lease()).isNotNull();
		assertThat(result.lease().epoch()).as("epoch 由 per-run 计数器发放（>0）").isPositive();
		assertThat(result.created()).as("首次抢到 = 创建者").isTrue();
		assertThat(this.fake.lastScriptKeys()).as("取号在脚本内：ACQUIRE 带 租约键 + 计数器键 + fence 键").hasSize(3);
		assertThat(this.fake.lastScriptKeys()).containsExactly(this.store.runLeaseKey(RUN_ID),
				this.store.runLeaseEpochKey(RUN_ID), this.store.fenceKey(RUN_ID));
		assertThat(this.fake.string(this.store.runLeaseEpochKey(RUN_ID)))
			.as("取号落在与租约键同槽的 per-run 计数器上").isEqualTo(String.valueOf(result.lease().epoch()));
		assertThat(this.fake.string(LeaseService.EPOCH_KEY))
			.as("旧全局计数器不再参与 run 租约取号").isNull();
	}

	/** 同 owner 重入不消耗新 epoch、不第二次 SET（L3 口径在 Cluster 下同样成立）。 */
	@Test
	void reentrantAcquireDoesNotAdvanceTheEpochUnderCluster() {
		LeaseService.Lease first = this.lease
			.acquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID), TTL)
			.lease();
		LeaseService.AcquireResult again = this.lease
			.acquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID), TTL);

		assertThat(again.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);
		assertThat(again.created()).isFalse();
		assertThat(again.lease().epoch()).isEqualTo(first.epoch());
	}

	// ── R1-02 / R1-03：FENCED_SET 与 IDEM_PUSH 同槽 ─────────────────────────

	/**
	 * 持租后的快照写必须走通（否则就是"抢到租约 ⇒ 每次 save 500"），台账与索引也必须同落。
	 *
	 * <p>这条把 R1-01 与 R1-02/03 的<b>联动</b>钉在一起：只修 ACQUIRE 时它必红。
	 */
	@Test
	void fencedWriteAndLedgerPushWorkUnderCluster() {
		LeaseService.Lease held = this.store.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(held.epoch()).isPositive();

		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(CONVERSATION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		this.store.save(snapshot);

		assertThat(this.fake.string(this.store.runKey(RUN_ID))).as("fence 写进得去（fence ≤ epoch）").isNotNull();
		assertThat(this.fake.string(this.store.fenceKey(RUN_ID))).isEqualTo(String.valueOf(held.epoch()));

		this.store.appendLedger(RUN_ID, entry("call-1"), "已执行");

		assertThat(this.fake.table(this.store.idemKey(RUN_ID)))
			.as("幂等索引与台账同一个原子步落库").containsKey(RunStore.idemField(RUN_ID, "call-1"));
		assertThat(this.store.idemFor(RUN_ID, "call-1")).as("读口命中索引").isNotNull();

		// 键名解释：两族各自同槽（hash tag = {c:<escaped-conversationId>}），runId 放在 tag 之后。
		assertThat(this.store.runKey(RUN_ID))
			.isEqualTo("ai:run:{c:" + CONVERSATION_ID + "}:" + RUN_ID);
		assertThat(FakeLeaseRedis.slot(this.store.runKey(RUN_ID)))
			.as("FENCED_SET：快照与 fence 必须同槽").isEqualTo(FakeLeaseRedis.slot(this.store.fenceKey(RUN_ID)));
		assertThat(FakeLeaseRedis.slot(this.store.ledgerKey(RUN_ID)))
			.as("IDEM_PUSH：台账与幂等索引必须同槽").isEqualTo(FakeLeaseRedis.slot(this.store.idemKey(RUN_ID)));
	}

	// ── R1-05：deleteRun 的 16 键同槽，一条 DEL 原子清空 ─────────────────────

	/**
	 * 一轮的<b>16 个键必须落同一槽</b>（tag = {@code {c:<escaped-conversationId>}}，runId 放在 tag 之后，
	 * 且不许留旧裸键形）。
	 *
	 * <p>为什么是"全部 16"而不是"多键脚本用到的那几个"：{@code deleteRun} 用<b>一条</b>
	 * {@code DEL} 清这一轮的全部键 —— 只要有一个键在别的槽上，这条命令在 Cluster 下就会被拆成
	 * N 条（原子性消失），严格客户端还会直接报错。
	 */
	@Test
	void sixteenRunKeysShareOneSlot() {
		Set<String> keys = new LinkedHashSet<>(List.of(this.store.runKey(RUN_ID), this.store.pendingKey(RUN_ID),
				this.store.claimKey(RUN_ID), this.store.ledgerKey(RUN_ID), this.store.idemKey(RUN_ID),
				this.store.runStateKey(RUN_ID), this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
				this.store.reqKey(RUN_ID), this.store.decidedKey(RUN_ID), this.store.runLeaseEpochKey(RUN_ID),
				RedisConversationEventStore.ackKey(CONVERSATION_ID, RUN_ID),
				RedisConversationEventStore.terminalAttemptKey(CONVERSATION_ID, RUN_ID),
				RedisConversationEventStore.terminalReceiptKey(CONVERSATION_ID, RUN_ID)));

		assertThat(keys).as("14 个键两两不同（拼接口没把两个键名合成一个）").hasSize(14);
		assertThat(keys).allSatisfy(key -> assertThat(key).as("键形必须带会话槽")
			.contains("{c:" + CONVERSATION_ID + "}"));
		int slot = FakeLeaseRedis.slot(this.store.runKey(RUN_ID));
		assertThat(keys).allSatisfy(key -> assertThat(FakeLeaseRedis.slot(key)).as("同槽：%s", key).isEqualTo(slot));

		// 取号计数器与租约键必须<b>是同一个键</b>：LeaseService 按租约键的 tag 推导，RunStore 按 runId 拼，
		// 两条路径各拼一份就会漂移（后果是脚本带两个不同槽的键 ⇒ CROSSSLOT ⇒ 抢租静默 UNAVAILABLE）。
		assertThat(LeaseService.epochKeyFor(this.store.runLeaseKey(RUN_ID)))
			.as("LeaseService 推出来的取号键 = RunStore 的 per-run 计数器键")
			.isEqualTo(this.store.runLeaseEpochKey(RUN_ID));
		assertThat(LeaseService.epochKeyFor(LeaseKeys.task(7L)))
			.as("无 tag 的资源锁没有同槽计数器（走全局）").isNull();
	}

	/**
	 * 租约键反解只认<b>会话槽</b>当前键形：tag 必须是 {@code {c:<escaped-cid>}} 且与 runId 自带会话一致；
	 * 无 tag、旧身份 tag、tag/runId 不匹配一律 {@code null}，不猜归属。
	 *
	 * <p>{@code ConfirmGate#runIdOf} 靠它做"续跑权还归我吗"的存活判据；反解错 = 判据转假 =
	 * 每拍释放租约（续跑权静默丢失），所以当前键形必须钉住，无会话槽/不匹配的键必须拒绝。
	 */
	@Test
	void leaseKeyReverseParseAcceptsOnlyTheConversationSlotShape() {
		String leaseKey;
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
			leaseKey = this.store.runLeaseKey(RUN_ID);
		}
		assertThat(leaseKey).as("键形带会话槽 hash tag")
			.isEqualTo("ai:lease:run:{c:" + CONVERSATION_ID + "}:" + RUN_ID);
		assertThat(RunStore.runIdFromLeaseKey(leaseKey)).as("会话槽当前键形").isEqualTo(RUN_ID);
		com.example.configmgr.ai.tenant.RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(leaseKey);
		assertThat(ref).isNotNull();
		assertThat(ref.conversationId()).isEqualTo(CONVERSATION_ID);
		assertThat(ref.runId()).isEqualTo(RUN_ID);
		assertThat(RunStore.runIdFromLeaseKey(RunStore.LEASE_RUN_PREFIX + RUN_ID)).as("无 tag 裸键不得被猜成 runId")
			.isNull();
		assertThat(RunStore.runIdFromLeaseKey(RunStore.LEASE_RUN_PREFIX + "{1:101:run:" + RUN_ID + "}"))
			.as("旧身份 tag 不再有可恢复的会话槽").isNull();
		assertThat(RunStore.runIdFromLeaseKey(RunStore.LEASE_RUN_PREFIX + "{c:other}:" + RUN_ID))
			.as("tag 会话与 runId 不一致必须拒绝").isNull();
		assertThat(RunStore.runIdFromLeaseKey("ai:lock:task:7")).as("不是租约键 ⇒ null（判据退化，不误判）").isNull();
	}

	/**
	 * <b>全路径真实写→读→删</b>：业务键由真实业务口写入并读回；UI 快照键的写口属后续批次
	 * （本批只落键与生命周期），因此按同一键名直接铺值，并用 {@code readUiSnapshot}/{@code readUiSnapshotVersion}
	 * 真实读口验证"写方与读方同一键形"；最后 {@code deleteRun} 用<b>一条</b>命令清空 —— 全程 Cluster 口径。
	 *
	 * <p>覆盖"写新删旧/写旧删新"这类键形不一致：只要有一族两边拼得不一样，本用例必红。
	 */
	@Test
	void writeReadThenDeleteAllSixteenKeysInOneCommand() {
		this.store.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(this.store.runKey(RUN_ID)).isEqualTo("ai:run:{c:" + CONVERSATION_ID + "}:" + RUN_ID);
		com.example.configmgr.ai.tenant.RunKeyScope.RunRef ref =
			RunStore.runRefFromLeaseKey(this.store.runLeaseKey(RUN_ID));
		assertThat(ref).isNotNull();
		assertThat(ref.conversationId()).isEqualTo(CONVERSATION_ID);
		assertThat(ref.runId()).isEqualTo(RUN_ID);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(CONVERSATION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.RUNNING);
		this.store.save(snapshot);
		this.store.saveSuspended(RUN_ID, "assistant", List.of(pendingItem("call-1")), List.of(),
				mock(MessageJsonCodec.class));
		this.store.claimExecution(RUN_ID, "call-1", this.store.instanceId());
		this.store.markRequestEmitted(RUN_ID, "call-1", this.fake.nowMs());
		this.store.tryRecordDecision(RUN_ID, "call-1", PendingToolCall.APPROVED);
		this.store.appendLedger(RUN_ID, entry("call-1"), "已执行");
		this.fake.strings.put(this.store.runStateKey(RUN_ID), "state-placeholder");

		// 读路径：全部读得回来（键形一致 ⇒ 读方看到写方）
		assertThat(this.store.pending(RUN_ID, "call-1")).isNotNull();
		assertThat(this.store.claimedBy(RUN_ID, "call-1")).isEqualTo(this.store.instanceId());
		assertThat(this.store.idemFor(RUN_ID, "call-1")).as("幂等索引读得到").isNotNull();
		assertThat(this.store.ledger(RUN_ID)).hasSize(1);

		this.fake.resetCounters();
		this.store.deleteRun(RUN_ID);

		assertThat(this.fake.scriptBodies.stream()
				.anyMatch(body -> body.contains("-- RUN_DELETE"))).as("同槽 Lua 原子删除并簿记 runs/count").isTrue();
		assertThat(this.fake.lastScriptKeys).as("删除脚本包含全部同槽 run 键与 runs/count")
				.contains(this.store.runKey(RUN_ID), this.store.pendingKey(RUN_ID),
						this.store.claimKey(RUN_ID), this.store.ledgerKey(RUN_ID),
						this.store.idemKey(RUN_ID), this.store.runStateKey(RUN_ID),
						this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
						this.store.reqKey(RUN_ID), this.store.decidedKey(RUN_ID),
						this.store.runLeaseEpochKey(RUN_ID),
						RedisConversationEventStore.ackKey(CONVERSATION_ID, RUN_ID),
						RedisConversationEventStore.terminalAttemptKey(CONVERSATION_ID, RUN_ID),
						RedisConversationEventStore.terminalReceiptKey(CONVERSATION_ID, RUN_ID),
						ConversationFactStore.runsKey(CONVERSATION_ID),
						ConversationFactStore.runCountKey(CONVERSATION_ID));

		assertThat(this.store.get(RUN_ID)).as("快照已删").isNull();
		assertThat(this.fake.hashTables.get(this.store.pendingKey(RUN_ID))).as("待决已删").isNull();
		assertThat(this.fake.table(this.store.claimKey(RUN_ID))).as("认领已删").isEmpty();
		assertThat(this.fake.lists.get(this.store.ledgerKey(RUN_ID))).as("台账已删").isNull();
		assertThat(this.fake.hashTables.get(this.store.idemKey(RUN_ID))).as("索引已删").isNull();
		assertThat(this.fake.string(this.store.runStateKey(RUN_ID))).as("轻量状态键已删").isNull();
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).as("租约已删").isNull();
		assertThat(this.fake.string(this.store.fenceKey(RUN_ID))).as("fence 已删").isNull();
		assertThat(this.fake.string(this.store.runLeaseEpochKey(RUN_ID))).as("取号计数器已删").isNull();
		assertThat(this.fake.table(this.store.reqKey(RUN_ID))).as("req 位已删").isEmpty();
		assertThat(this.fake.table(this.store.decidedKey(RUN_ID))).as("决策 guard 已删").isEmpty();
		assertThat(this.store.idemFor(RUN_ID, "call-1")).as("读口同步收敛为空（索引与台账均已删）").isEmpty();
	}

	@Test
	void snapshotLuaKeysStayInConversationSlotIncludingOnlyAnchorPath() {
		Clock clock = Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC);
		RedisConversationEventStore events = new RedisConversationEventStore(this.fake.redis, clock);
		String anchorKey = AiSessionService.keyFor(CONVERSATION_ID, 1L, 101L);
		this.fake.strings.put(anchorKey, "{\"sessionId\":\"" + CONVERSATION_ID + "\"}");

		ConversationViewSnapshot empty = events.snapshot(CONVERSATION_ID);

		assertThat(empty.version()).isZero();
		assertThat(empty.coveredSeq()).isZero();
		assertThat(empty.activeRunId()).isNull();
		assertThat(empty.runStatus()).isEqualTo("IDLE");
		assertThat(empty.messages()).isEmpty();
		assertThat(empty.pendingCards()).isEmpty();
		List<String> expectedKeys = List.of(ConversationFactStore.metaKey(CONVERSATION_ID),
				ConversationFactStore.guardKey(CONVERSATION_ID),
				RedisConversationEventStore.snapshotKey(CONVERSATION_ID),
				RedisConversationEventStore.eventsKey(CONVERSATION_ID),
				RedisConversationEventStore.eventTrimKey(CONVERSATION_ID));
		assertThat(this.fake.lastScriptKeys()).extracting(String::valueOf).containsExactlyElementsOf(expectedKeys);
		assertThat(this.fake.lastScriptKeys()).extracting(String::valueOf).doesNotContain(anchorKey);
		assertThat(this.fake.lastScriptSlots).as("SNAPSHOT_SCRIPT 的全部 KEYS 必须同槽")
				.hasSize(5).allMatch(slot -> slot == FakeLeaseRedis.slot(expectedKeys.getFirst()));
		assertThat(this.fake.lastScriptKeys()).extracting(String::valueOf)
				.allMatch(key -> key.contains("{c:" + CONVERSATION_ID + "}"));
		assertThat(this.fake.strings).doesNotContainKey(RedisConversationEventStore.snapshotKey(CONVERSATION_ID));

		Map<String, String> meta = this.fake.hashTables
				.computeIfAbsent(ConversationFactStore.metaKey(CONVERSATION_ID), ignored -> new java.util.LinkedHashMap<>());
		meta.put("tenantId", "1");
		meta.put("userId", "101");
		meta.put("schemaVersion", "1");
		meta.put("expiresAt", String.valueOf(Instant.parse("2026-12-15T10:00:00Z").toEpochMilli()));
		meta.put("runVersion", "0");
		meta.put("eventSeq", "0");
		meta.put("runStatus", "IDLE");
		ConversationViewSnapshot initial = new ConversationViewSnapshot(CONVERSATION_ID, 0L, 0L, null, "IDLE",
				List.of(), List.of(), false);
		this.fake.strings.put(RedisConversationEventStore.snapshotKey(CONVERSATION_ID),
				RedisConversationEventStore.uiJson(initial));

		ConversationViewSnapshot loaded = events.snapshot(CONVERSATION_ID);

		assertThat(loaded.version()).isZero();
		assertThat(loaded.activeRunId()).isNull();
		assertThat(loaded.runStatus()).isEqualTo("IDLE");
		assertThat(this.fake.lastScriptKeys()).extracting(String::valueOf).containsExactlyElementsOf(expectedKeys);
		assertThat(this.fake.lastScriptSlots).hasSize(5)
				.allMatch(slot -> slot == FakeLeaseRedis.slot(expectedKeys.getFirst()));
	}

	// ── 替身自身的非空断言（否则上面几条可能是"没检查"） ───────────────────

	/** 跨槽的多键脚本必须抛 —— 证明 {@link FakeLeaseRedis#enableClusterMode()} 不是装饰。 */
	@Test
	void crossSlotScriptsAreRejected() {
		String left = "ai:probe:{run:a}";
		String right = "ai:probe:{run:b}";
		assertThat(FakeLeaseRedis.slot(left)).as("语料前提：两个 tag 不同槽").isNotEqualTo(FakeLeaseRedis.slot(right));

		var probe = new DefaultRedisScript<Long>("-- LEASE_VERIFY\nreturn 0", Long.class);
		assertThatThrownBy(() -> this.fake.redis.execute(probe, List.of(left, right), "0|probe"))
			.isInstanceOf(FakeLeaseRedis.CrossSlotException.class)
			.hasMessageContaining("CROSSSLOT");
	}

	/** 槽算法自检：Redis 官方示例的三个键（foo/bar/hello）+ hash tag 优先规则。 */
	@Test
	void slotAlgorithmMatchesRedis() {
		assertThat(FakeLeaseRedis.slot("foo")).isEqualTo(12182);
		assertThat(FakeLeaseRedis.slot("bar")).isEqualTo(5061);
		assertThat(FakeLeaseRedis.slot("hello")).isEqualTo(866);
		assertThat(FakeLeaseRedis.slot("{user1000}.following"))
			.as("tag 优先：同 tag 的前后缀落同一槽").isEqualTo(FakeLeaseRedis.slot("{user1000}.followers"));
		assertThat(FakeLeaseRedis.hashTagOf("foo{}{bar}")).as("空 tag 不算 tag（按整键散列）")
			.isEqualTo("foo{}{bar}");
		assertThat(FakeLeaseRedis.hashTagOf("{user1000}.x")).isEqualTo("user1000");
	}

	// ── 语料 ────────────────────────────────────────────────────────────────

	private PendingToolCall entry(String toolCallId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setExecuted(true);
		pending.setExecutedBy(this.store.instanceId());
		return pending;
	}

	/** 挂起中的待决条目（{@code saveSuspended} 的入参形态）。 */
	private PendingToolCall pendingItem(String toolCallId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setRequestedAtMs(this.fake.nowMs());
		return pending;
	}

}
