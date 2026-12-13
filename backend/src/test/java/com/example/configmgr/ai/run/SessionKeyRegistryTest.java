package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话级键族登记表（超时面治理批① 第 11 项）。
 *
 * <p>锁三件事：<b>清点不缺项</b>（run 级 19 + session 级 7）、<b>续期面口径不变</b>
 * （心跳 exactly 8〔含 {@code ai:xtrim} 与 UI 快照/版本；读侧在此之外追加 5 个面〕）、
 * <b>取消信号的 TTL 与会话同寿</b>（600s → 会话内容 TTL，默认 26h）。
 */
class SessionKeyRegistryTest {

	private static final String CID = "conv-session-registry";

	private static final String RUN_ID = TestRunIds.of(CID, "session-registry");

	private static final String OTHER_RUN_ID = TestRunIds.of(CID, "session-registry-other");

	private static final String CANCEL_RUN = TestRunIds.of(CID, "cancel-flag");

	private static final String CANCEL_RUN_2 = TestRunIds.of(CID, "cancel-flag-2");

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void openIdentity() {
		// 键构造器按当前身份拼键。作用域只覆盖本用例，用例结束立即关闭 ——
		// 类初始化期开一个永不关闭的作用域会把 1/101 泄漏给同一 JVM 内后续测试。
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	@Test
	void registryCoversRunAndSessionScopesWithoutGaps() {
		assertThat(SessionKeyRegistry.entries()).hasSize(27);
		assertThat(SessionKeyRegistry.entries()).filteredOn(e -> e.scope() == SessionKeyRegistry.Scope.RUN)
			.as("run 级 20 条（含轻量状态键、claim、xtrim 低水位、per-run 取号计数器、业务活动锚点、UI 快照/版本与终态 outbox）")
			.hasSize(20);
		assertThat(SessionKeyRegistry.entries()).filteredOn(e -> e.scope() == SessionKeyRegistry.Scope.SESSION)
			.as("session 级 7 条（session:current + ctx 两件套 + safety + create_task 草案 + 活动续期游标 + 反馈 HASH）")
			.hasSize(7);
		assertThat(SessionKeyRegistry.entries()).extracting(SessionKeyRegistry.Entry::prefix)
			.contains("ai:run:", "ai:runstate:", "ai:pending:", "ai:seq:", "ai:xevents:", "ai:xtrim:", "ai:req:",
					"ai:decided:", "ai:fence:run:", "ai:lease:epoch:", "ai:cancel:", "ai:beat:", "ai:activity:",
					"ai:ledger:", "ai:idem:", "ai:claim:", "ai:observed:", "ai:uisnap:", "ai:uiver:", "ai:termout:",
					"ai:session:current:", "ai:ctx:",
					"ai:ctx:ledger:", "ai:safety:", "ai:ctdraft:", "ai:session:user-activity-shard:", "ai:fb:");
	}

	@Test
	void heartbeatFaceIncludesXtrimAndUiSnapshotKeys() {
		// 红线：RunStoreSlidingTtlTest 断言 renewSuspensionTtl 的 5 个键都续到；R1 追加 ai:xtrim（内容键）；
		// UI 恢复批追加 ai:uisnap/ai:uiver（快照与版本随会话同寿）
		// （L-139 后逐键 try，不再锁"恰好 5 次调用"的形态）
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.HEARTBEAT)).containsExactly(
				"ai:run:", "ai:runstate:", "ai:pending:", "ai:seq:", "ai:xevents:", "ai:xtrim:",
				"ai:uisnap:", "ai:uiver:", "ai:termout:");
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT)).hasSize(9);
	}

	@Test
	void terminalOutboxJoinsTheHeartbeatFace() {
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.HEARTBEAT))
			.contains("ai:termout:");
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT))
			.as("终态 outbox 与 run 同寿：心跳面 9 键").hasSize(9);
	}

	@Test
	void readFaceAddsTheContractSlotsTheCancelSignalAndTheEpochCounter() {
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.READ)).containsExactly(
				"ai:req:", "ai:decided:", "ai:fence:run:", "ai:lease:epoch:", "ai:cancel:");
	}

	@Test
	void heartbeatAndReadFacesTogetherCoverTheElevenTouchKeys() {
		// touchActiveRun = 心跳 9（含 xtrim、UI 快照/版本、终态 outbox）+ 读侧 5
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT)).hasSize(9);
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.READ)).hasSize(5);
	}

	@Test
	void globalAndShortLivedKeysAreExplicitlyOutOfTheRegistry() {
		assertThat(SessionKeyRegistry.entries()).extracting(SessionKeyRegistry.Entry::prefix)
			.as("全局键/租约/锁不进会话级登记表")
			.doesNotContain("ai:cfg:ver", "ai:rate:session:", "ai:rate:ip:", "ai:lease:run:", "ai:lock:");
	}

	@Test
	void keyBuildersAgreeWithTheStorePublicKeyMethods() {
		RunStore store = new RunStore(new FakeLeaseRedis().redis,
				this.properties);
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.READ))
			.extracting(builder -> builder.apply(RUN_ID))
			.containsExactly(store.reqKey(RUN_ID), store.decidedKey(RUN_ID), store.fenceKey(RUN_ID),
					store.runLeaseEpochKey(RUN_ID), CancellationRegistry.cancelKey(RUN_ID));
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT))
			.extracting(builder -> builder.apply(RUN_ID))
			.containsExactly(store.runKey(RUN_ID), store.runStateKey(RUN_ID), store.pendingKey(RUN_ID),
					store.seqKey(RUN_ID), store.xeventsKey(RUN_ID),
					RunStore.runScopedKey(RedisFrameStore.XTRIM_PREFIX, RUN_ID), store.uiSnapshotKey(RUN_ID),
					store.uiSnapshotVersionKey(RUN_ID), store.terminalOutboxKey(RUN_ID));
	}

	/**
	 * 取号计数器登记为 <b>per-run</b>：同一会话的两轮得到两个键，且与 LeaseService 的实际推导逐字一致。
	 *
	 * <p>若登记表仍按 tag 拼计数器（{@code ai:lease:epoch:{c:<cid>}}），同会话多轮会共用一条
	 * fence 线；登记键与实际取号键分叉则会让续期/删除作用在空键上。
	 */
	@Test
	void epochEntryIsPerRun() {
		RunStore store = new RunStore(new FakeLeaseRedis().redis, this.properties);
		Function<String, String> epochBuilder = SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.READ)
			.stream()
			.filter(builder -> builder.apply(RUN_ID).startsWith(LeaseService.EPOCH_PREFIX))
			.findFirst()
			.orElseThrow(() -> new AssertionError("取号计数器必须登记在读侧续期面"));

		String epochA = epochBuilder.apply(RUN_ID);
		String epochB = epochBuilder.apply(OTHER_RUN_ID);

		assertThat(epochA).as("登记的 per-run 取号键 = RunStore 的计数器键").isEqualTo(store.runLeaseEpochKey(RUN_ID));
		assertThat(epochB).isEqualTo(store.runLeaseEpochKey(OTHER_RUN_ID));
		assertThat(epochA).as("同会话不同 run 不得共用一个计数器").isNotEqualTo(epochB);
		assertThat(epochA).as("登记键必须与 LeaseService 实际推导逐字一致")
			.isEqualTo(LeaseService.epochKeyFor(store.runLeaseKey(RUN_ID)));
	}

	@Test
	void activityAnchorIsRegisteredOnTheWriteFaceOnly() {
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.WRITE))
			.as("ai:activity 与 ai:beat 同属随写续期，不挤占心跳/读侧续期面")
			.contains("ai:activity:");
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.HEARTBEAT))
			.doesNotContain("ai:activity:");
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.READ))
			.doesNotContain("ai:activity:");
	}

	// ── 取消信号：600s → 会话内容 TTL（默认 26h） ──────────────────────────

	@Test
	void cancelFlagTtlEqualsTheSessionContentTtl() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		CancellationRegistry registry = new CancellationRegistry(fake.redis, this.properties);

		registry.cancel(CANCEL_RUN, "inst-a");

		assertThat(fake.string(CancellationRegistry.cancelKey(CANCEL_RUN))).as("权威标志已写")
			.isEqualTo("inst-a");
		assertThat(fake.expiry(CancellationRegistry.cancelKey(CANCEL_RUN)))
			.as("取消信号随会话共亡（原 600s = total-budget×2；现为口子 24h + 固定 2h 宽限）")
			.isEqualTo(Duration.ofHours(26));
	}

	@Test
	void cancelFlagTtlFollowsAConfiguredSessionContentTtl() {
		AiProperties custom = new AiProperties();
		custom.setSessionTtl(Duration.ofHours(6));
		FakeLeaseRedis fake = new FakeLeaseRedis();
		CancellationRegistry registry = new CancellationRegistry(fake.redis, custom);

		registry.cancel(CANCEL_RUN_2, "inst-a");

		assertThat(fake.expiry(CancellationRegistry.cancelKey(CANCEL_RUN_2)))
			.as("口子 6h ⇒ 内容 8h（固定 2h 宽限）")
			.isEqualTo(Duration.ofHours(8));
	}

}
