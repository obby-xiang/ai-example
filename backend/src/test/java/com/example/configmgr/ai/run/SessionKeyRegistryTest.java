package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话级键族登记表（超时面治理批① 第 11 项）。
 *
 * <p>锁三件事：<b>清点不缺项</b>（run 级 18 + session 级 6）、<b>续期面口径不变</b>
 * （心跳 exactly 6〔含 {@code ai:xtrim}；读侧在此之外追加 6 个面，含 {@code ai:task:create}〕）、
 * <b>取消信号的 TTL 与会话同寿</b>（600s → 会话内容 TTL，默认 26h）。
 */
class SessionKeyRegistryTest {

	static {
		com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	private final AiProperties properties = new AiProperties();

	@Test
	void registryCoversRunAndSessionScopesWithoutGaps() {
		assertThat(SessionKeyRegistry.entries()).hasSize(25);
		assertThat(SessionKeyRegistry.entries()).filteredOn(e -> e.scope() == SessionKeyRegistry.Scope.RUN)
			.as("run 级 19 条（含轻量状态键、claim、xtrim 低水位、per-run 取号计数器、create_task 创建槽、导入 undo 与业务活动锚点）")
			.hasSize(19);
		assertThat(SessionKeyRegistry.entries()).filteredOn(e -> e.scope() == SessionKeyRegistry.Scope.SESSION)
			.as("session 级 6 条（session:current + ctx 两件套 + safety + create_task 草案 + 活动续期游标）")
			.hasSize(6);
		assertThat(SessionKeyRegistry.entries()).extracting(SessionKeyRegistry.Entry::prefix)
			.contains("ai:run:", "ai:runstate:", "ai:pending:", "ai:seq:", "ai:xevents:", "ai:xtrim:", "ai:req:",
					"ai:decided:", "ai:importundo:", "ai:fence:run:", "ai:lease:epoch:", "ai:cancel:", "ai:task:create:", "ai:beat:",
					"ai:activity:",
					"ai:ledger:", "ai:idem:", "ai:claim:", "ai:observed:", "ai:session:current:", "ai:ctx:",
					"ai:ctx:ledger:", "ai:safety:", "ai:ctdraft:", "ai:session:user-activity-shard:")
			.doesNotContain("ai:fb:");
	}

	@Test
	void heartbeatFaceIncludesXtrimAlongsideTheOriginalFive() {
		// 红线：RunStoreSlidingTtlTest 断言 renewSuspensionTtl 的 5 个键都续到；R1 追加 ai:xtrim（内容键）
		// （L-139 后逐键 try，不再锁"恰好 5 次调用"的形态）
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.HEARTBEAT)).containsExactly(
				"ai:run:", "ai:runstate:", "ai:pending:", "ai:seq:", "ai:xevents:", "ai:xtrim:");
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT)).hasSize(6);
	}

	@Test
	void readFaceAddsTheContractSlotsTheCancelSignalAndTheEpochCounter() {
		assertThat(SessionKeyRegistry.renewalPrefixes(SessionKeyRegistry.Renewal.READ)).containsExactly(
				"ai:req:", "ai:decided:", "ai:importundo:", "ai:fence:run:", "ai:lease:epoch:", "ai:cancel:",
				"ai:task:create:");
	}

	@Test
	void heartbeatAndReadFacesTogetherCoverTheTwelveTouchKeys() {
		// touchActiveRun = 心跳 6（含 xtrim）+ 读侧 6（含取号计数器与 create_task 创建槽）
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT)).hasSize(6);
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.READ)).hasSize(7);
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
			.extracting(builder -> builder.apply("r1"))
			.containsExactly(store.reqKey("r1"), store.decidedKey("r1"), store.importUndoKey("r1"),
					store.fenceKey("r1"), store.runLeaseEpochKey("r1"), CancellationRegistry.cancelKey("r1"),
					AiTaskCreationStore.runSlotKey("r1"));
		assertThat(SessionKeyRegistry.renewalKeys(SessionKeyRegistry.Renewal.HEARTBEAT))
			.extracting(builder -> builder.apply("r1"))
			.containsExactly(store.runKey("r1"), store.runStateKey("r1"), store.pendingKey("r1"), store.seqKey("r1"),
					store.xeventsKey("r1"), RunStore.runScopedKey(RedisFrameStore.XTRIM_PREFIX, "r1"));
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

		registry.cancel("run-cancel", "inst-a");

		assertThat(fake.string(CancellationRegistry.cancelKey("run-cancel"))).as("权威标志已写")
			.isEqualTo("inst-a");
		assertThat(fake.expiry(CancellationRegistry.cancelKey("run-cancel")))
			.as("取消信号随会话共亡（原 600s = total-budget×2；现为口子 24h + 固定 2h 宽限）")
			.isEqualTo(Duration.ofHours(26));
	}

	@Test
	void cancelFlagTtlFollowsAConfiguredSessionContentTtl() {
		AiProperties custom = new AiProperties();
		custom.setSessionTtl(Duration.ofHours(6));
		FakeLeaseRedis fake = new FakeLeaseRedis();
		CancellationRegistry registry = new CancellationRegistry(fake.redis, custom);

		registry.cancel("run-cancel-2", "inst-a");

		assertThat(fake.expiry(CancellationRegistry.cancelKey("run-cancel-2")))
			.as("口子 6h ⇒ 内容 8h（固定 2h 宽限）")
			.isEqualTo(Duration.ofHours(8));
	}

}
