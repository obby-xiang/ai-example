package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RunKeyScope;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link LeaseService} 的设施语义（B23L1 批②a / 设计稿 §2.2）。
 *
 * <h2>为什么整族都走 Lua</h2>
 * 抢/续/放三条路径都收敛成一次 {@code redis.execute(RedisScript, keys, args)}（L7）：
 * 比对与删除在同一原子步内完成，避免 {@code GET} → Java 比对 → {@code DEL} 之间租约
 * 过期被别的实例重抢后误删新租约（本类 L6 锁的就是这一语义）。
 *
 * <p>epoch 取号是<b>与租约键同槽</b>的 per-run 计数器（{@code ai:lease:epoch:{c:<cid>}:<runId>}），
 * {@code INCR + SET} 在同一条 Lua 里（评审 I-1：取号与占用一旦分开，迟到者会用更小的号占租、
 * 让这一轮永久写不进去）。计数器与 fence 同面同寿：TTL 只约束"这一任/这一轮活多久"，
 * 但不允许比 fence 先过期（否则号从 1 重来又被残留 fence 拒死）。L4 锁"新 epoch 严格更大"。
 */
class LeaseServiceTest {

	private static final String CID = "conv-lease-service";

	private static final String RUN_ID = TestRunIds.of(CID, "lease-service");

	private static final String OTHER_RUN_ID = TestRunIds.of(CID, "lease-service-other");

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	/**
	 * 生产键形（run 租约带 {@code {c:<cid>}} tag，runId 在 tag 之后）：取号走<b>与租约键同槽</b>
	 * 的 per-run 计数器，{@code INCR + SET} 在同一条 Lua 里 —— 这才是线上跑的那条路径（评审 I-1）。
	 * 无 tag 的资源锁路径由 {@code LeaseServiceDistinctOwnerTest} 覆盖。
	 */
	private final String KEY = this.store.runLeaseKey(RUN_ID);

	/** 与 {@link #KEY} 同槽的 per-run 取号计数器（{@code tag + ":" + runId}）。 */
	private final String EPOCH_KEY = this.store.runLeaseEpochKey(RUN_ID);

	/** 与 {@link #KEY} 同槽的 fence（生产路径的第三个键：取号时与它对齐）。 */
	private final String FENCE_KEY = this.store.fenceKey(RUN_ID);

	private final FakeRenewScheduler scheduler = new FakeRenewScheduler();

	private final LeaseService service = new LeaseService(this.fake.redis, this.properties, this.scheduler, "inst-a");

	private final LeaseService other = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-b");

	private final Duration ttl = Duration.ofSeconds(30);

	@BeforeEach
	void resetCounters() {
		this.fake.resetCounters();
	}

	/** L1：空键可抢，epoch &gt; 0，TTL = 30s。 */
	@Test
	void acquiresAFreeKeyWithAFreshEpochAndTheConfiguredTtl() {
		this.properties.setSessionTtl(Duration.ofHours(48));
		Optional<LeaseService.Lease> acquired = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl);

		assertThat(acquired).isPresent();
		assertThat(acquired.get().epoch()).as("epoch 由 per-run INCR 发放，从 1 起").isPositive();
		assertThat(acquired.get().owner()).isEqualTo("inst-a");
		assertThat(this.fake.expiry(KEY)).as("租约 TTL = 传入的 30s").isEqualTo(Duration.ofSeconds(30));
		assertThat(this.fake.expiry(EPOCH_KEY)).as("计数器 TTL = 会话内容 TTL（48h 口子先压 24h，再 +2h）")
			.isEqualTo(Duration.ofHours(26));
		assertThat(this.fake.string(KEY)).isEqualTo(acquired.get().epoch() + "|inst-a");
		assertThat(this.fake.string(EPOCH_KEY)).as("per-run 计数器（与租约键同槽）").isEqualTo(
				String.valueOf(acquired.get().epoch()));
		assertThat(this.fake.string(LeaseService.EPOCH_KEY)).as("旧全局计数器不再参与 run 租约取号").isNull();
	}

	/** L1b：默认口子 24h ⇒ 计数器写时 TTL = 内容 26h。 */
	@Test
	void epochCounterUsesTheDefaultContentTtl() {
		Optional<LeaseService.Lease> acquired = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl);

		assertThat(acquired).isPresent();
		assertThat(this.fake.expiry(EPOCH_KEY)).as("默认口子 24h + 2h ⇒ 26h")
			.isEqualTo(Duration.ofHours(26));
	}

	/** L1c：较小口子仍固定 +2h ⇒ 6h 口子的计数器 TTL 为 8h。 */
	@Test
	void epochCounterFollowsASmallerConfiguredContentTtl() {
		this.properties.setSessionTtl(Duration.ofHours(6));

		Optional<LeaseService.Lease> acquired = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl);

		assertThat(acquired).isPresent();
		assertThat(this.fake.expiry(EPOCH_KEY)).as("6h 口子 + 2h ⇒ 8h").isEqualTo(Duration.ofHours(8));
	}

	/**
	 * 取号键必须带完整后缀：tag 后为空一律抛 {@link IllegalArgumentException}，不得让不同用途
	 * 静默共享同一计数器；无 tag 的资源锁没有同槽计数器（走全局）。
	 */
	@Test
	void epochKeyRequiresAFullSuffixAfterTheTag() {
		String tagOnlyKey = RunStore.LEASE_RUN_PREFIX + RunKeyScope.tag(RUN_ID);

		assertThatThrownBy(() -> LeaseService.epochKeyFor(tagOnlyKey))
			.as("tag 后无后缀 ⇒ 不得退化成会话级共享计数器")
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(LeaseService.epochKeyFor(LeaseKeys.task(7L))).as("无 tag 的资源锁走全局计数器").isNull();
	}

	/** L2：已被他实例占用 ⇒ 拒绝且不覆盖原值、不消耗新 epoch。 */
	@Test
	void refusesAnOccupiedKeyWithoutOverwritingIt() {
		LeaseService.Lease held = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		String epochAfterFirst = this.fake.string(EPOCH_KEY);

		assertThat(this.other.tryAcquireFenced(KEY, FENCE_KEY, this.ttl)).as("占用者不是自己 ⇒ 抢不到").isEmpty();

		assertThat(this.fake.string(KEY)).as("原值不得被覆盖").isEqualTo(held.epoch() + "|inst-a");
		assertThat(this.fake.string(EPOCH_KEY)).as("被拒不取号（GET 命中在 INCR 之前返回）").isEqualTo(epochAfterFirst);
	}

	/** L3：同实例可重入 —— 同一 epoch，且 Redis 只发生一次 SET。 */
	@Test
	void reentrantAcquireReturnsTheSameEpochWithASingleSet() {
		LeaseService.Lease first = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		LeaseService.Lease second = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();

		assertThat(second.epoch()).as("可重入 ⇒ 同一 epoch").isEqualTo(first.epoch());
		assertThat(this.fake.sets.get()).as("可重入不得再 SET 一次").isEqualTo(1);
		assertThat(this.fake.scriptCalls.get()).as("进程内持租视图短路：第二次连脚本都不进").isEqualTo(1);
	}

	/** L4：TTL 到点后可被别的实例抢到，且新 epoch 严格更大（号不回退）。 */
	@Test
	void expiredLeaseCanBeAcquiredWithAStrictlyGreaterEpoch() {
		LeaseService.Lease first = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.fake.dropKey(KEY);

		LeaseService.Lease second = this.other.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();

		assertThat(second.epoch()).as("过期后重抢：新 epoch 严格更大").isGreaterThan(first.epoch());
		assertThat(second.owner()).isEqualTo("inst-b");
	}

	/** L5：续租比对 epoch —— 错 epoch / 错 owner 一律不续（返回 false，TTL 不动）。 */
	@Test
	void renewRejectsAMismatchedEpochOrOwner() {
		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.fake.expiries.put(KEY, Duration.ofSeconds(1));

		assertThat(this.service.isRenewed(new LeaseService.Lease(KEY, lease.epoch() + 1, "inst-a"), this.ttl))
				.as("错 epoch ⇒ 不续").isFalse();
		assertThat(this.service.isRenewed(new LeaseService.Lease(KEY, lease.epoch(), "inst-b"), this.ttl))
				.as("错 owner ⇒ 不续").isFalse();
		assertThat(this.fake.expiry(KEY)).as("失败的续租不得改 TTL").isEqualTo(Duration.ofSeconds(1));

		assertThat(this.service.isRenewed(lease, this.ttl)).as("对得上 ⇒ 续").isTrue();
		assertThat(this.fake.expiry(KEY)).isEqualTo(Duration.ofSeconds(30));
	}

	/** L6：释放比对 epoch —— 错 epoch 不删；删除在 Lua 脚本内与比对同一步完成。 */
	@Test
	void releaseOnlyDeletesItsOwnEpoch() {
		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();

		assertThat(this.service.release(new LeaseService.Lease(KEY, lease.epoch() + 1, "inst-a")))
				.as("错 epoch ⇒ 不删（否则会删掉新主人的租约）").isFalse();
		assertThat(this.fake.string(KEY)).isEqualTo(lease.epoch() + "|inst-a");

		assertThat(this.service.release(lease)).as("对得上 ⇒ 删").isTrue();
		assertThat(this.fake.string(KEY)).isNull();
		assertThat(this.fake.scriptDeletes.get()).as("删除发生在脚本里（比对与删除同一原子步）").isEqualTo(1);
	}

	/**
	 * R30：释放脚本异常时精确清掉本进程这一任的 held 并停续租，保留 UNAVAILABLE 墓碑；
	 * Redis 键交给原 TTL 收敛，之后同 owner 可重新抢到更高 epoch。
	 */
	@Test
	void releaseFailureRemovesHeldAndStopsRenew() {
		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(lease);
		this.fake.failRelease(true);

		assertThat(this.service.release(lease)).isFalse();

		assertThat(this.service.heldEpoch(KEY)).as("释放失败也不得留下本地 held 视图").isZero();
		assertThat(this.scheduler.activeCount()).as("释放失败必须停止续租").isZero();
		assertThat(this.service.authority(KEY)).as("保留 UNAVAILABLE 墓碑（写入仍只读）")
			.isEqualTo(LeaseService.LeaseAuthority.UNAVAILABLE);
		assertThat(this.fake.string(KEY)).as("Redis 键由原 TTL 收敛，不做伪删除")
			.isEqualTo(lease.epoch() + "|inst-a");
		assertThat(this.fake.expiry(KEY)).isEqualTo(this.ttl);

		this.fake.failRelease(false);
		this.fake.advanceTime(this.ttl.plusSeconds(1));
		LeaseService.Lease reacquired = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		assertThat(reacquired.epoch()).as("旧 held 不得永久挡住同 owner 重抢").isGreaterThan(lease.epoch());
		assertThat(this.service.authority(KEY)).isEqualTo(LeaseService.LeaseAuthority.HELD);
	}

	/**
	 * 迟到的旧 epoch release 失败不得误杀同 (key, owner) 的新一任：held、写权限与续租任务
	 * 都必须仍归新一任。
	 */
	@Test
	void lateReleaseFailureDoesNotStopNewEpoch() {
		LeaseService.Lease oldLease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(oldLease);
		this.fake.dropKey(KEY);
		assertThat(this.service.verifyHeld(KEY, oldLease.epoch())).as("旧任已丢租并清掉本地视图")
			.isEqualTo(LeaseService.Hold.LOST);
		LeaseService.Lease newLease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(newLease);
		assertThat(newLease.epoch()).isGreaterThan(oldLease.epoch());

		this.fake.failRelease(true);
		assertThat(this.service.release(oldLease)).isFalse();

		assertThat(this.service.heldEpoch(KEY)).as("新一任的 held 不得被旧 release 摘掉")
			.isEqualTo(newLease.epoch());
		assertThat(this.service.authority(KEY)).as("旧 release 失败不得把新一任毒化为只读")
			.isEqualTo(LeaseService.LeaseAuthority.HELD);
		assertThat(this.scheduler.activeCount()).as("新一任的续租任务必须保留").isEqualTo(1);

		this.fake.expiries.put(KEY, Duration.ofSeconds(1));
		this.scheduler.tick();
		assertThat(this.fake.renewCalls.get()).as("新一任仍按自己的 token 续租").isPositive();
		assertThat(this.fake.expiry(KEY)).isEqualTo(this.ttl);
		assertThat(this.service.heldEpoch(KEY)).isEqualTo(newLease.epoch());
	}

	/**
	 * 迟到的旧 epoch release 自然返回 released=0（Redis 现值已是同 owner 的新一任）时，不得把
	 * 新一任毒化成只读：held、HELD 与续租任务都必须仍归新一任。
	 */
	@Test
	void lateReleasedZeroDoesNotPoisonNewEpoch() {
		LeaseService.Lease oldLease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(oldLease);
		this.fake.dropKey(KEY);
		assertThat(this.service.verifyHeld(KEY, oldLease.epoch())).as("旧任已丢租并清掉本地视图")
			.isEqualTo(LeaseService.Hold.LOST);
		LeaseService.Lease newLease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(newLease);
		assertThat(newLease.epoch()).isGreaterThan(oldLease.epoch());

		assertThat(this.service.release(oldLease)).as("旧 token 已不是 Redis 现值 ⇒ 脚本自然返回 0").isFalse();

		assertThat(this.service.heldEpoch(KEY)).as("新一任的 held 不得被旧 release 摘掉")
			.isEqualTo(newLease.epoch());
		assertThat(this.service.authority(KEY)).as("released=0 不得把新一任毒化为只读")
			.isEqualTo(LeaseService.LeaseAuthority.HELD);
		assertThat(this.scheduler.activeCount()).as("新一任的续租任务必须保留").isEqualTo(1);

		this.fake.expiries.put(KEY, Duration.ofSeconds(1));
		this.scheduler.tick();
		assertThat(this.fake.renewCalls.get()).as("下一拍仍按新一任的 token 续租").isPositive();
		assertThat(this.fake.expiry(KEY)).as("续租成功 ⇒ TTL 回到配置值").isEqualTo(this.ttl);
		assertThat(this.service.heldEpoch(KEY)).as("续租后仍归新一任").isEqualTo(newLease.epoch());
		assertThat(this.service.authority(KEY)).as("续租成功后仍是可写").isEqualTo(LeaseService.LeaseAuthority.HELD);
	}

	/** L7：抢/续/放三条写路径都只走 Lua —— 不出现裸 DEL / SET / HSET。 */
	@Test
	void allWritePathsGoThroughOneScriptCallEach() {
		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.isRenewed(lease, this.ttl);
		this.service.release(lease);

		verify(this.fake.redis, times(3)).execute(any(RedisScript.class), anyList(), any(Object[].class));
		verify(this.fake.redis, never()).delete(org.mockito.ArgumentMatchers.anyString());
		verify(this.fake.redis, never()).delete(anyList());
		assertThat(this.fake.templateDeletes.get()).as("模板级 DEL 一次都没有").isZero();
		assertThat(this.fake.scriptCalls.get()).isEqualTo(3);
	}

	/** L8：Redis 不可用 ⇒ 显式降级（返回 empty、不抛、leaseOk=false）。 */
	@Test
	void degradesExplicitlyWhenRedisIsDown() {
		this.fake.down = true;

		assertThatCode(() -> {
			assertThat(this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl)).as("降级 = 调用方走进程内互斥").isEmpty();
			assertThat(this.service.isRenewed(new LeaseService.Lease(KEY, 1L, "inst-a"), this.ttl)).isFalse();
			assertThat(this.service.release(new LeaseService.Lease(KEY, 1L, "inst-a"))).isFalse();
		}).doesNotThrowAnyException();

		assertThat(this.service.leaseOk()).as("降级必须可观测").isFalse();
		assertThat(this.service.heldEpoch(KEY)).as("降级期间不假装持租").isZero();

		this.fake.down = false;
		assertThat(this.service.leaseOk()).as("探针恢复后回绿").isTrue();
	}

	/** L9：{@code heldEpoch} 是进程内所有权视图（按 key 独立、释放即归零）。 */
	@Test
	void heldEpochIsAProcessLocalOwnershipView() {
		assertThat(this.service.heldEpoch(KEY)).isZero();

		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		assertThat(this.service.heldEpoch(KEY)).isEqualTo(lease.epoch());
		assertThat(this.service.heldEpoch(this.store.runLeaseKey(OTHER_RUN_ID))).as("键之间互不影响").isZero();
		assertThat(this.other.heldEpoch(KEY)).as("别的实例不共享进程内视图").isZero();

		this.service.release(lease);
		assertThat(this.service.heldEpoch(KEY)).isZero();
	}

	/**
	 * 同 (key, owner) 跨 epoch：新任务替换旧任务；旧 tick 即使已取消后被强制执行，也不能停新任务。
	 */
	@Test
	void markDrivingReplacesOlderEpochWithoutOldTickStoppingNewTask() {
		CapturingRenewScheduler capturing = new CapturingRenewScheduler();
		LeaseService epochService = new LeaseService(this.fake.redis, this.properties, capturing, "inst-a");
		LeaseService.Lease oldLease = epochService.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		epochService.markDriving(oldLease);
		Runnable oldTick = capturing.task(0);

		this.fake.dropKey(KEY);
		assertThat(epochService.verifyHeld(KEY, oldLease.epoch(), oldLease.owner()))
			.as("旧 epoch 已丢租并清掉本地视图").isEqualTo(LeaseService.Hold.LOST);
		LeaseService.Lease newLease = epochService.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		assertThat(newLease.epoch()).isGreaterThan(oldLease.epoch());
		epochService.markDriving(newLease);
		assertThat(capturing.activeCount()).as("同 (key, owner) 只保留新 epoch 一个任务").isEqualTo(1);

		oldTick.run();
		assertThat(capturing.activeCount()).as("旧 tick 不得停掉新任务").isEqualTo(1);
		assertThat(epochService.heldEpoch(KEY)).isEqualTo(newLease.epoch());
		assertThat(epochService.authority(KEY)).isEqualTo(LeaseService.LeaseAuthority.LOST);

		capturing.runActive();
		assertThat(this.fake.renewCalls.get()).as("新 epoch 的 tick 用新 token 续租").isPositive();
		assertThat(epochService.authority(KEY)).as("成功续租清掉旧 LOST 墓碑").isEqualTo(LeaseService.LeaseAuthority.HELD);
	}

	/** L10：markDriving 按 renewInterval 续租，release 之后停。 */
	@Test
	void markDrivingRenewsOnTheConfiguredIntervalUntilRelease() {
		LeaseService.Lease lease = this.service.tryAcquireFenced(KEY, FENCE_KEY, this.ttl).orElseThrow();
		this.service.markDriving(lease);
		this.service.markDriving(lease);

		assertThat(this.scheduler.activeCount()).as("同一个 key 只登记一个续租任务").isEqualTo(1);
		assertThat(this.scheduler.interval()).as("续租间隔 = app.ai.lease.renew-interval（10s）")
				.isEqualTo(Duration.ofSeconds(10));

		this.fake.expiries.put(KEY, Duration.ofSeconds(1));
		this.scheduler.tick();
		assertThat(this.fake.renewCalls.get()).as("tick 一次 ⇒ 续租一次").isEqualTo(1);
		assertThat(this.fake.expiry(KEY)).isEqualTo(Duration.ofSeconds(30));

		this.service.release(lease);
		this.scheduler.tick();
		assertThat(this.fake.renewCalls.get()).as("释放之后不再续租").isEqualTo(1);
		assertThat(this.scheduler.activeCount()).isZero();
	}

	/** 可强制运行已取消旧任务的调度替身（跨 epoch 迟到 tick）。 */
	private static final class CapturingRenewScheduler implements LeaseService.RenewScheduler {

		private final java.util.List<Task> tasks = new java.util.ArrayList<>();

		@Override
		public AutoCloseable schedule(Runnable runnable, Duration interval) {
			Task task = new Task(runnable);
			this.tasks.add(task);
			return () -> task.cancelled = true;
		}

		Runnable task(int index) {
			return this.tasks.get(index).runnable;
		}

		int activeCount() {
			int active = 0;
			for (Task task : this.tasks) {
				if (!task.cancelled) {
					active++;
				}
			}
			return active;
		}

		void runActive() {
			for (Task task : this.tasks) {
				if (!task.cancelled) {
					task.runnable.run();
				}
			}
		}

		private static final class Task {

			private final Runnable runnable;

			private boolean cancelled;

			private Task(Runnable runnable) {
				this.runnable = runnable;
			}

		}

	}

}
