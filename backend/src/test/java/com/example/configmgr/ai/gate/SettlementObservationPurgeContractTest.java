package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>结算观测位的销毁契约</b>（复审 C-1；<b>Task 3 可直接复用本类</b>）。
 *
 * <p>绑定要求：会话销毁必须删除<b>全部</b> AI 归属数据 —— 身份段键
 * {@code ai:observed:<tenantId>:<userId>:<runId>} 不能只等 TTL。
 * 本类把「销毁方该怎么调用 + 失败怎么处理」写成可执行契约，Task 3 在
 * {@code AiSessionPurgeService#deleteObservabilityKeys}（与 {@code ai:beat:}/{@code ai:activity:}/
 * {@code ai:cancel:} 同列）接线时照 {@link #purgeAll} 的三行实现即可：
 * <ol>
 * <li>{@code store.observedKey(runId)} 取键（与 {@code claim} 写入的是同一个键）；</li>
 * <li>{@code store.purge(runId)} 一次清两个面（Redis 键 + 进程内表），幂等；</li>
 * <li>返回 {@code false} ⇒ 记进既有 {@code errors}（走 {@code SessionPurgeRetryRunner} 的
 * 重试语义），不要静默。</li>
 * </ol>
 */
class SettlementObservationPurgeContractTest {

	private static final String RUN_ID = "run-observed-purge";

	private static final String OTHER_RUN = "run-observed-purge-other";

	private static final String CALL_ID = "call-observed-purge";

	private final AiProperties properties = new AiProperties();

	/** 销毁后：Redis 键（不是等 TTL）+ 进程内面都清；同 id 重新可抢（新的一轮语义）。 */
	@Test
	void purgeDeletesTheRedisKeyAndTheInProcessFace() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			FakeObservationRedis fake = new FakeObservationRedis();
			SettlementObservationStore store = new SettlementObservationStore(fake.template, this.properties);
			store.claim(RUN_ID, CALL_ID).claimed();
			store.claim(OTHER_RUN, CALL_ID).claimed();

			assertThat(purgeAll(store, List.of(RUN_ID))).as("销毁成功不产生错误项").isEmpty();

			assertThat(fake.hasKey(store.observedKey(RUN_ID))).as("Redis 键已删（不是等 TTL）").isFalse();
			assertThat(fake.hasKey(store.observedKey(OTHER_RUN))).as("只删本 run，不误伤别的轮").isTrue();
			assertThat(store.claim(RUN_ID, CALL_ID).claimed()).as("销毁后重新可抢").isTrue();
		}
	}

	/** STO-02：观测位 TTL 与其余会话内容键同取 clamp 后的 {@code getEffectiveSessionContentTtl()}。 */
	@Test
	void observationTtlUsesTheClampedEffectiveSessionTtl() {
		FakeObservationRedis fake = new FakeObservationRedis();
		AiProperties properties = new AiProperties();
		properties.setSessionTtl(Duration.ofHours(48));
		SettlementObservationStore store = new SettlementObservationStore(fake.template, properties);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			store.claim(RUN_ID, CALL_ID);

			assertThat(fake.ttlMillis).containsEntry(store.observedKey(RUN_ID), Duration.ofHours(26).toMillis());
		}
	}

	/** STO-06：无身份上下文直接失败，不存在 legacy 无身份键形。 */
	@Test
	void observedKeyFailsClosedWithoutIdentityInsteadOfUsingALegacyKey() {
		SettlementObservationStore store = new SettlementObservationStore();

		assertThatThrownBy(() -> store.observedKey(RUN_ID)).isInstanceOf(IllegalStateException.class);
	}

	/** 无 Redis（轻装配/单测）时，清的就是进程内那唯一一份面。 */
	@Test
	void purgeAlsoClearsTheInProcessFace() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			SettlementObservationStore memoryOnly = new SettlementObservationStore();
			assertThat(memoryOnly.claim(RUN_ID, CALL_ID).claimed()).isTrue();

			assertThat(purgeAll(memoryOnly, List.of(RUN_ID))).isEmpty();

			assertThat(memoryOnly.claim(RUN_ID, CALL_ID).claimed()).as("进程内面已清").isTrue();
		}
	}

	/** DEL 失败必须如实上报（调用方记 errors 走既有重试），不能静默成功。 */
	@Test
	void purgeReportsRedisFailureSoTheCallerCanRetry() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			FakeObservationRedis fake = new FakeObservationRedis();
			SettlementObservationStore store = new SettlementObservationStore(fake.template, this.properties);
			store.claim(RUN_ID, CALL_ID).claimed();
			fake.failDelete = true;

			assertThat(purgeAll(store, List.of(RUN_ID))).as("失败必须进错误集").hasSize(1)
				.allSatisfy(error -> assertThat(error).contains(RUN_ID).contains("ai:observed"));
		}
	}

	/** 销毁不存在的轮次不算错（幂等；重复销毁/空会话都安全）。 */
	@Test
	void purgingAnUnknownRunIsIdempotent() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			FakeObservationRedis fake = new FakeObservationRedis();
			SettlementObservationStore store = new SettlementObservationStore(fake.template, this.properties);

			assertThat(purgeAll(store, List.of(RUN_ID, RUN_ID))).isEmpty();
		}
	}

	/**
	 * <b>R-I-2 联合契约</b>：Task 3 的销毁面按 {@code TenantKeyScope.scoped("ai:observed:", runId)}
	 * 取身份段键 {@code ai:observed:<tenantId>:<userId>:<runId>} 后单键 DEL（与 claim/purge 同源的
	 * 键形；用例刻意不引用本类的键常量）。本用例用同一口径独立拼键再删，验证 {@code claim} 写的
	 * 确实是那把键 ⇒ 任一侧改名都会在这里失配，而不是在生产上静默少删。
	 */
	@Test
	void destroySideLiteralDeleteTargetsTheKeyClaimWrote() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			FakeObservationRedis fake = new FakeObservationRedis();
			SettlementObservationStore store = new SettlementObservationStore(fake.template, this.properties);
			store.claim(RUN_ID, CALL_ID).claimed();
			store.claim(OTHER_RUN, CALL_ID).claimed();
			String observedKey = TenantKeyScope.scoped("ai:observed:", RUN_ID);
			String otherKey = TenantKeyScope.scoped("ai:observed:", OTHER_RUN);

			assertThat(Boolean.TRUE.equals(fake.template.delete(observedKey)))
				.as("按销毁方口径（身份段键）删到了 claim 写的那把键").isTrue();
			assertThat(fake.hasKey(observedKey)).isFalse();
			assertThat(fake.hasKey(otherKey)).as("只删本 run，不误伤别的轮").isTrue();
			assertThat(store.claim(RUN_ID, CALL_ID).claimed()).as("删后重新可抢（键名一致 ⇒ 仲裁位真的没了）").isTrue();
		}
	}

	/**
	 * <b>Task 3 的接线形状</b>（照抄即可）：逐 run {@code purge}，失败收集为错误项 ——
	 * 与 {@code AiSessionPurgeService} 既有的 {@code errors} + 重试语义同形，不需要新机制。
	 */
	private static List<String> purgeAll(SettlementObservationStore store, List<String> runIds) {
		List<String> errors = new ArrayList<>();
		for (String runId : runIds) {
			if (!store.purge(runId)) {
				errors.add("run[" + runId + "]: ai:observed 删除失败（可重试）");
			}
		}
		return errors;
	}

}
