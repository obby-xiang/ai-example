package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 认领值升级为 {@code <epoch>|<instanceId>}（B23L1 批②a / 方案第 3 条）。
 *
 * <p>动机：认领（{@code ai:claim:}，HSETNX）只回答"谁抢到"，不回答"以哪一任租约抢到的"。
 * 续跑权带 epoch 之后，执行认领必须能与之对账（换主后的旧认领不得被当成有效执行权），
 * 因此值里前置 epoch；<b>HSETNX 的原子性一点不改</b>，只是值多一段前缀。
 *
 * <p>兼容红线：{@code claimedBy()} 必须剥前缀 —— 既有断言
 * {@code ToolFrameSequenceConformanceTest:180} 拿它跟 {@code instanceId()} 比，
 * 零改动是硬要求；同时"旧裸值"（本批之前写入的 Redis 数据）也要原样返回。
 */
class RunStoreClaimEpochTest {

	static {
		// 类初始化即计算 run 键：先建立身份作用域，避免静态初始化阶段被 fail-closed 拒绝。
		com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	private static final String RUN_ID = "run-claim-epoch";

	private static final String CALL_ID = "call-1";

	private static final String CLAIM_KEY = RunStore.runScopedKey(RunStore.CLAIM_PREFIX, RUN_ID);

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-a");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.lease);

	/** E5a：无租约时认领值为 {@code 0|<instanceId>}，{@code claimedBy()} 剥前缀后仍是实例标识。 */
	@Test
	void claimValueCarriesTheEpochPrefix() {
		assertThat(this.store.tryClaimExecution(RUN_ID, CALL_ID, this.store.instanceId()).isWon()).isTrue();

		String raw = this.fake.table(CLAIM_KEY).get(CALL_ID);
		assertThat(raw).as("认领值 = <epoch>|<instanceId>（无租约 ⇒ epoch=0）")
				.matches("0\\|" + Pattern.quote(this.store.instanceId()));
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).as("claimedBy 必须剥前缀（既有断言零改动）")
				.isEqualTo(this.store.instanceId());
	}

	/** E5b：持租时认领值带上该租约 epoch，并回写到条目的 {@code claimedEpoch}。 */
	@Test
	void claimValueCarriesTheHeldLeaseEpoch() {
		this.fake.seedEpoch(this.store.runLeaseEpochKey(RUN_ID), 4L);
		LeaseService.Lease runLease = this.store.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(runLease.epoch()).as("per-run 计数器从铺好的 4 起 +1").isEqualTo(5L);
		seedPending();

		assertThat(this.store.tryClaimExecution(RUN_ID, CALL_ID, this.store.instanceId()).isWon()).isTrue();

		assertThat(this.fake.table(CLAIM_KEY).get(CALL_ID))
				.isEqualTo("5|" + this.store.instanceId());
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isEqualTo(this.store.instanceId());
		PendingToolCall claimed = this.store.pending(RUN_ID, CALL_ID);
		assertThat(claimed.getClaimedEpoch()).as("条目记下认领所用 epoch（additive）").isEqualTo(5L);
		assertThat(claimed.isExecuted()).isTrue();
	}

	/** E5 清理：旧裸值不再兼容，必须显式报错，不得当成未认领。 */
	@Test
	void legacyBareClaimValueIsRejected() {
		this.fake.table(CLAIM_KEY).put(CALL_ID, "instance-legacy-host-pid1-abc123");

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.claimedBy(RUN_ID, CALL_ID))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("claim");
	}

	/** 合法当前形态：0|instance 与正 epoch 仍可读；不法值全部拒绝；字段不存在才是未认领。 */
	@Test
	void invalidClaimValuesAreRejectedAndMissingFieldRemainsUnclaimed() {
		assertThat(this.store.claimedBy(RUN_ID, "missing")).isNull();

		for (String invalid : new String[] {
				"",
				"|inst",
				"0|",
				"0|   ",
				"-1|inst",
				"abc|inst",
				"1|",
				"1"}) {
			this.fake.table(CLAIM_KEY).put(CALL_ID, invalid);
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.claimedBy(RUN_ID, CALL_ID))
					.as("invalid claim must fail closed: " + invalid)
					.isInstanceOf(IllegalStateException.class);
		}

		this.fake.table(CLAIM_KEY).put(CALL_ID, "0|inst-a");
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isEqualTo("inst-a");
		this.fake.table(CLAIM_KEY).put(CALL_ID, "12|inst-b");
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isEqualTo("inst-b");
	}

	/** claim 键按会话内容 TTL 滑动续期（默认 26h）。 */
	@Test
	void claimKeyKeepsTheSessionTtl() {
		seedPending();

		this.store.tryClaimExecution(RUN_ID, CALL_ID, this.store.instanceId());

		assertThat(this.fake.expiry(CLAIM_KEY)).as("claim 键 TTL 随会话内容 TTL")
				.isEqualTo(Duration.ofHours(26));
	}

	private void seedPending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("create_task");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.APPROVED);
		this.store.putPending(RUN_ID, pending);
	}

}
