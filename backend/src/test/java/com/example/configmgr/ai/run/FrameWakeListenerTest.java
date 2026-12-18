package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B23L1 批① · 唤醒监听的生命周期与扇出（M8/M10）。
 *
 * <p>
 * 两条硬约束：<b>按连接</b>（首个目标订阅、最后一个目标退订，重复登记不重复订阅）与
 * <b>单目标失败不拖累其他目标</b>（一个 run 的坏目标不能把同拍其他 run 的唤醒吞掉）。
 */
class FrameWakeListenerTest {

	private static final String RUN_ID = "run-wake";

	private final FakeWakeBus bus = new FakeWakeBus();

	private static final com.example.configmgr.ai.tenant.TenantUser TENANT =
			new com.example.configmgr.ai.tenant.TenantUser(1L, 101L);

	private final FrameWakeListener listener = new FrameWakeListener(this.bus);

	private boolean register(String runId, FrameWakeListener.WakeTarget target) {
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return this.listener.isRegistered(runId, target);
		}
	}

	private int targetCount() {
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return this.listener.targetCount(TENANT, RUN_ID);
		}
	}

	@Test
	void firstTargetSubscribesAndLastTargetUnsubscribes() {
		RecordingTarget first = new RecordingTarget("first");
		RecordingTarget second = new RecordingTarget("second");

		register(RUN_ID, first);
		assertThat(this.bus.subscribes).as("首个目标 ⇒ 建订阅").isEqualTo(1);
		register(RUN_ID, second);
		assertThat(this.bus.subscribes).as("第二个目标不重复订阅（按 run 一条订阅）").isEqualTo(1);
		assertThat(targetCount()).isEqualTo(2);

		this.listener.unregister(RUN_ID, first);
		assertThat(this.bus.unsubscribes).as("还有目标在 ⇒ 不退订").isZero();
		assertThat(this.bus.subscribed(RUN_ID)).isTrue();

		this.listener.unregister(RUN_ID, second);
		assertThat(this.bus.unsubscribes).as("最后一个目标 ⇒ 退订").isEqualTo(1);
		assertThat(this.bus.subscribed(RUN_ID)).isFalse();
		assertThat(targetCount()).isZero();
	}

	@Test
	void duplicateRegistrationIsIdempotent() {
		RecordingTarget target = new RecordingTarget("t");
		register(RUN_ID, target);
		register(RUN_ID, target);

		assertThat(targetCount()).isEqualTo(1);
		this.listener.unregister(RUN_ID, target);
		assertThat(this.bus.subscribed(RUN_ID)).as("注销一次即释放（目标集按引用去重）").isFalse();
	}

	@Test
	void wakeIsDispatchedToEveryRegisteredTarget() {
		RecordingTarget first = new RecordingTarget("first");
		RecordingTarget second = new RecordingTarget("second");
		register(RUN_ID, first);
		register(RUN_ID, second);

		this.bus.publish(RUN_ID, 7L, false);

		assertThat(first.wakes).containsExactly(7L);
		assertThat(second.wakes).containsExactly(7L);
	}

	@Test
	void aFailingTargetDoesNotSwallowTheWake() {
		RecordingTarget broken = new RecordingTarget("broken") {
			@Override
			public void onWake(String runId, long upperBoundSeq) {
				throw new IllegalStateException("目标自己的故障");
			}
		};
		RecordingTarget healthy = new RecordingTarget("healthy");
		register(RUN_ID, broken);
		register(RUN_ID, healthy);

		this.bus.publish(RUN_ID, 3L, false);

		assertThat(healthy.wakes).as("一个目标抛异常不影响其他目标").containsExactly(3L);
	}

	@Test
	void anErrorFromOneTargetDoesNotLatchWakeDispatch() {
		AtomicBoolean firstCall = new AtomicBoolean(true);
		RecordingTarget fatal = new RecordingTarget("fatal") {
			@Override
			public void onWake(String runId, long upperBoundSeq) {
				if (firstCall.compareAndSet(true, false)) {
					throw new AssertionError("目标以 Error 失败");
				}
			}
		};
		RecordingTarget healthy = new RecordingTarget("healthy");
		register(RUN_ID, fatal);
		register(RUN_ID, healthy);

		assertThatThrownBy(() -> this.bus.publish(RUN_ID, 1L, false)).isInstanceOf(AssertionError.class);

		this.bus.publish(RUN_ID, 2L, false);

		assertThat(healthy.wakes).as("目标抛 Error 不得把本桶的唤醒分发永久闩死").containsExactly(2L);
	}

	@Test
	void unregisterOfAnUnknownTargetIsNoOp() {
		this.listener.unregister(RUN_ID, new RecordingTarget("ghost"));
		assertThat(this.bus.unsubscribes).isZero();
		assertThat(this.listener.subscribedRuns()).isZero();
	}

	// ── Task 1：强制重建订阅与并发恢复 ──────────────────────────────────────

	@Test
	@SuppressWarnings("unchecked")
	void ensureRecoversLostHandleWithOneReplacementAndFlushesPendingUpper() {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("lost-handle");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();
		recovery.lose(oldGeneration);

		Map<String, Object> buckets = (Map<String, Object>) ReflectionTestUtils.getField(local, "buckets");
		Object bucket = buckets.get(FrameWakeListener.keyOf(TENANT, RUN_ID));
		assertThat(bucket).isNotNull();
		ReflectionTestUtils.setField(bucket, "subscription", null);
		recovery.deliver(oldGeneration, 33L);
		assertThat(target.wakes).as("丢失句柄期间不得直接投递").isEmpty();

		assertThat(registerOn(local, RUN_ID, target)).as("句柄丢失的既有桶必须进入单飞安装路径").isTrue();
		long replacementGeneration = recovery.lastInstalledGeneration();
		assertThat(replacementGeneration).isGreaterThan(oldGeneration);
		assertThat(recovery.activeGenerations).containsExactly(replacementGeneration);
		assertThat(recovery.subscribeCalls.get()).isEqualTo(2);
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(1);
		assertThat(target.wakes).as("重装成功后补投丢失期间合并的上界").containsExactly(33L);
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
	}

	@Test
	void failedReplacementRetryBySurvivingTargetInstallsSingleReplacementAndFlushesUpper() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget targetA = new RecordingTarget("surviving-owner");
		RecordingTarget targetB = new RecordingTarget("surviving-guest");
		assertThat(registerOn(local, RUN_ID, targetA)).isTrue();
		assertThat(registerOn(local, RUN_ID, targetB)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = false;
		AtomicBoolean resubscribeResult = new AtomicBoolean(true);
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, targetA)),
				"resubscribe-k3-failure");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		long failedGeneration = recovery.attemptedGenerations.get(1);

		assertThat(registerOn(local, RUN_ID, targetB)).as("RESUBSCRIBING 期间 B 的 ensure 返回 false").isFalse();
		assertThat(registerOn(local, RUN_ID, targetA)).as("RESUBSCRIBING 期间 A 的 ensure 也返回 false").isFalse();
		assertThat(recovery.subscribeCalls.get()).as("RESUBSCRIBING 期间不得安装第二句柄").isEqualTo(2);
		recovery.deliver(oldGeneration, 55L);
		assertThat(targetA.wakes).isEmpty();
		assertThat(targetB.wakes).isEmpty();

		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).isFalse();
		assertThat(local.subscribedRuns()).isZero();
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(2);
		assertThat(local.registrationCount()).isEqualTo(2);
		assertThat(recovery.activeGenerations).isEmpty();
		assertThat(recovery.closedGenerations).contains(oldGeneration);

		local.unregister(RUN_ID, targetA);
		assertThat(targetCountOf(local, RUN_ID)).as("A 退订后只剩 B").isEqualTo(1);
		assertThat(local.registrationCount()).isEqualTo(1);

		assertThat(registerOn(local, RUN_ID, targetB)).as("B 到期重试必须能恢复安装").isTrue();
		long replacementGeneration = recovery.lastInstalledGeneration();
		assertThat(replacementGeneration).isGreaterThan(failedGeneration);
		assertThat(recovery.activeGenerations).as("最终恰好一个有效替换句柄").containsExactly(replacementGeneration);
		assertThat(local.subscribedRuns()).isEqualTo(1);
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(1);
		assertThat(local.registrationCount()).isEqualTo(1);
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(targetB.wakes).as("保留的 pendingWakeUpper 必须在恢复安装后补投").containsExactly(55L);
		assertThat(registerOn(local, RUN_ID, targetB)).isTrue();
	}

	@Test
	void newAttachFallingIntoFailedBucketInstallsSingleReplacement() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget owner = new RecordingTarget("failed-bucket-owner");
		RecordingTarget newcomer = new RecordingTarget("new-attach");
		assertThat(registerOn(local, RUN_ID, owner)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = false;
		AtomicBoolean resubscribeResult = new AtomicBoolean(true);
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, owner)),
				"resubscribe-new-attach");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).isFalse();
		assertThat(local.subscribedRuns()).isZero();
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(1);

		assertThat(registerOn(local, RUN_ID, newcomer)).as("新 attach 落到同失败桶也必须能安装").isTrue();
		long replacementGeneration = recovery.lastInstalledGeneration();
		assertThat(recovery.activeGenerations).containsExactly(replacementGeneration);
		assertThat(local.subscribedRuns()).isEqualTo(1);
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(2);
		assertThat(local.registrationCount()).isEqualTo(2);
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(registerOn(local, RUN_ID, owner)).isTrue();
		assertThat(registerOn(local, RUN_ID, newcomer)).isTrue();
		recovery.deliver(replacementGeneration, 77L);
		assertThat(owner.wakes).containsExactly(77L);
		assertThat(newcomer.wakes).containsExactly(77L);
	}

	@Test
	void resubscribeIsMutuallyExclusiveWithEnsureAndLeavesOneReplacement() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget owner = new RecordingTarget("owner");
		RecordingTarget guest = new RecordingTarget("guest");
		assertThat(registerOn(local, RUN_ID, owner)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = true;
		AtomicBoolean resubscribeResult = new AtomicBoolean();
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, owner)),
				"resubscribe-owner");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).as("替换安装必须在途").isTrue();
		long replacementGeneration = recovery.attemptedGenerations.get(1);

		assertThat(recovery.journal).as("旧句柄必须在替换安装前关闭")
			.containsSubsequence("subscribe:" + oldGeneration, "close:" + oldGeneration,
					"subscribe:" + replacementGeneration);
		assertThat(local.subscribedRuns()).as("RESUBSCRIBING 期间不得宣称已订阅").isZero();
		assertThat(registerOn(local, RUN_ID, guest)).as("RESUBSCRIBING 期间 ensure 返回 false").isFalse();
		assertThat(registerOn(local, RUN_ID, owner)).as("RESUBSCRIBING 期间已确认目标也返回 false").isFalse();
		assertThat(local.isResubscribed(RUN_ID, guest)).as("RESUBSCRIBING 期间并发 resubscribe 被拒绝").isFalse();
		assertThat(recovery.subscribeCalls.get()).as("期间不得安装第二句柄").isEqualTo(2);
		assertThat(targetCountOf(local, RUN_ID)).as("并发 ensure 的目标必须保留").isEqualTo(2);
		assertThat(local.registrationCount()).isEqualTo(2);

		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscriber.isAlive()).isFalse();
		assertThat(resubscribeResult.get()).isTrue();
		assertThat(recovery.activeGenerations).containsExactly(replacementGeneration);
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(local.subscribedRuns()).isEqualTo(1);

		recovery.deliver(oldGeneration, 5L);
		assertThat(owner.wakes).as("旧代次回调不得直接投递").isEmpty();
		recovery.deliver(replacementGeneration, 17L);
		assertThat(owner.wakes).containsExactly(17L);
		assertThat(guest.wakes).as("RESUBSCRIBING 期间保留的客人也必须收到唤醒").containsExactly(17L);
		assertThat(registerOn(local, RUN_ID, guest)).isTrue();
	}

	@Test
	void resubscribeDuringInitialSubscribeReplacesInFlightHandleWithSingleReplacement() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("initial-in-flight");
		recovery.blockSubscribeCall = 1;
		recovery.blockedSubscribeSucceeds = true;

		AtomicBoolean initialResult = new AtomicBoolean(true);
		Thread initial = new Thread(() -> initialResult.set(registerOn(local, RUN_ID, target)), "initial-subscribe");
		initial.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		long initialGeneration = recovery.attemptedGenerations.getFirst();

		AtomicBoolean resubscribeResult = new AtomicBoolean();
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, target)),
				"resubscribe-initial");
		resubscriber.start();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscriber.isAlive()).isFalse();
		assertThat(resubscribeResult.get()).isTrue();
		long replacementGeneration = recovery.lastInstalledGeneration();
		assertThat(recovery.activeGenerations).containsExactly(replacementGeneration);

		recovery.releaseSubscribe();
		initial.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(initialResult.get()).as("旧的在途初始订阅不得覆盖替换句柄").isFalse();
		assertThat(recovery.activeGenerations).containsExactly(replacementGeneration);
		assertThat(recovery.closedGenerations).contains(initialGeneration);
		assertThat(local.subscribedRuns()).isEqualTo(1);
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
	}

	@Test
	void unregisterAndReattachDuringResubscribeLeavesExactlyOneValidSubscription() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("reattach");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = true;
		AtomicBoolean resubscribeResult = new AtomicBoolean(true);
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, target)),
				"resubscribe-unregister");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		long staleReplacementGeneration = recovery.attemptedGenerations.get(1);

		local.unregister(RUN_ID, target);
		assertThat(registerOn(local, RUN_ID, target)).as("摘桶后重挂必须立刻建立新订阅").isTrue();
		long reattachedGeneration = recovery.lastInstalledGeneration();
		assertThat(reattachedGeneration).isGreaterThan(staleReplacementGeneration);

		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).as("旧桶已被摘除，替换句柄必须作废").isFalse();
		assertThat(recovery.activeGenerations).containsExactly(reattachedGeneration);
		assertThat(recovery.closedGenerations).contains(oldGeneration, staleReplacementGeneration);
		assertThat(local.subscribedRuns()).isEqualTo(1);
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(1);
		assertThat(local.registrationCount()).isEqualTo(1);
		recovery.deliver(reattachedGeneration, 23L);
		assertThat(target.wakes).containsExactly(23L);
	}

	@Test
	void unregisterDuringResubscribeClosesReplacementWhenTargetsBecameEmpty() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("unregister-empty");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = true;
		AtomicBoolean resubscribeResult = new AtomicBoolean(true);
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, target)),
				"resubscribe-empty");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		long replacementGeneration = recovery.attemptedGenerations.get(1);

		local.unregister(RUN_ID, target);
		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).isFalse();
		assertThat(recovery.activeGenerations).as("目标已空时不得泄漏替换句柄").isEmpty();
		assertThat(recovery.closedGenerations).contains(oldGeneration, replacementGeneration);
		assertThat(local.subscribedRuns()).isZero();
		assertThat(targetCountOf(local, RUN_ID)).isZero();
		assertThat(local.registrationCount()).isZero();
	}

	@Test
	void wakeArrivingBetweenCloseAndInstallIsDeliveredAfterReplacementInstalls() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("close-install-wake");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = true;
		recovery.wakeBeforeReturnSeq = 42L;
		AtomicBoolean resubscribeResult = new AtomicBoolean();
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, target)),
				"resubscribe-close-install");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(target.wakes).as("安装完成前不得直接投递").isEmpty();

		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).isTrue();
		assertThat(recovery.activeGenerations).containsExactly(recovery.lastInstalledGeneration());
		assertThat(target.wakes).as("close 到 install 之间到达的上界必须在安装成功后补投").containsExactly(42L);
		assertThat(local.subscribedRuns()).isEqualTo(1);
	}

	@Test
	void staleCallbackCoalescesUpperBoundWithoutDirectDeliveryForNextLiveWake() {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("stale-callback");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();
		assertThat(local.isResubscribed(RUN_ID, target)).isTrue();
		long liveGeneration = recovery.lastInstalledGeneration();

		recovery.deliver(oldGeneration, 19L);
		assertThat(target.wakes).as("迟到旧回调不得直接投递").isEmpty();
		recovery.deliver(liveGeneration, 4L);
		assertThat(target.wakes).as("旧回调先合并 pendingWakeUpper，下一次实时唤醒必须带上更大的上界")
			.containsExactly(19L);
	}

	@Test
	void failedReplacementRetainsTargetsAndAllowsNextRetryWithPendingUpperBound() throws Exception {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("failed-install");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.blockSubscribeCall = recovery.subscribeCalls.get() + 1;
		recovery.blockedSubscribeSucceeds = false;
		AtomicBoolean resubscribeResult = new AtomicBoolean(true);
		Thread resubscriber = new Thread(() -> resubscribeResult.set(local.isResubscribed(RUN_ID, target)),
				"resubscribe-fail");
		resubscriber.start();
		assertThat(recovery.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		long failedGeneration = recovery.attemptedGenerations.get(1);
		recovery.deliver(oldGeneration, 27L);
		assertThat(target.wakes).isEmpty();

		recovery.releaseSubscribe();
		resubscriber.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(resubscribeResult.get()).isFalse();
		assertThat(local.subscribedRuns()).isZero();
		assertThat(targetCountOf(local, RUN_ID)).as("安装失败必须保留目标以便重试").isEqualTo(1);
		assertThat(local.registrationCount()).isEqualTo(1);
		assertThat(recovery.activeGenerations).isEmpty();
		assertThat(recovery.closedGenerations).contains(oldGeneration);

		assertThat(local.isResubscribed(RUN_ID, target)).as("下一次有界重试必须可再次安装").isTrue();
		long retryGeneration = recovery.lastInstalledGeneration();
		assertThat(retryGeneration).isGreaterThan(failedGeneration);
		assertThat(recovery.activeGenerations).containsExactly(retryGeneration);
		assertThat(target.wakes).as("失败前合并的旧上界必须在重试安装成功后补投").containsExactly(27L);
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
	}

	@Test
	void closeErrorRestoresRetryableStateAndRetainsTargetAndPendingUpper() {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("close-error");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();
		recovery.throwErrorOnCloseGeneration = oldGeneration;
		recovery.wakeDuringCloseSeq = 31L;

		assertThatThrownBy(() -> local.isResubscribed(RUN_ID, target)).isInstanceOf(AssertionError.class);

		assertThat(local.subscribedRuns()).as("Error 后不得停留 RESUBSCRIBING").isZero();
		assertThat(targetCountOf(local, RUN_ID)).as("Error 清理必须保留目标").isEqualTo(1);
		assertThat(local.registrationCount()).isEqualTo(1);
		assertThat(recovery.activeGenerations).isEmpty();
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(target.wakes).isEmpty();
		assertThat(local.isResubscribed(RUN_ID, target)).as("Error 清理后必须可重试").isTrue();
		assertThat(recovery.activeGenerations).containsExactly(recovery.lastInstalledGeneration());
		assertThat(target.wakes).as("Error 前合并的上界在重试成功后补投").containsExactly(31L);
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
	}

	@Test
	void replacementInstallFailureByExceptionAlsoClearsStateForNextRetry() {
		RecoveryBus recovery = new RecoveryBus();
		FrameWakeListener local = new FrameWakeListener(recovery);
		RecordingTarget target = new RecordingTarget("failed-exception");
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
		long oldGeneration = recovery.lastInstalledGeneration();

		recovery.throwSubscribeCall = recovery.subscribeCalls.get() + 1;
		assertThat(local.isResubscribed(RUN_ID, target)).isFalse();
		assertThat(local.subscribedRuns()).isZero();
		assertThat(targetCountOf(local, RUN_ID)).isEqualTo(1);
		assertThat(recovery.activeGenerations).isEmpty();
		assertThat(recovery.closedGenerations).contains(oldGeneration);
		assertThat(local.isResubscribed(RUN_ID, target)).as("清理后下一次重试必须成功").isTrue();
		assertThat(recovery.activeGenerations).containsExactly(recovery.lastInstalledGeneration());
		assertThat(registerOn(local, RUN_ID, target)).isTrue();
	}

	private static boolean registerOn(FrameWakeListener listener, String runId, FrameWakeListener.WakeTarget target) {
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return listener.isRegistered(runId, target);
		}
	}

	private static int targetCountOf(FrameWakeListener listener, String runId) {
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return listener.targetCount(TENANT, runId);
		}
	}

	private static final class RecoveryBus implements FrameWakeBus {

		final AtomicInteger subscribeCalls = new AtomicInteger();

		final Map<Long, LongConsumer> callbacks = new ConcurrentHashMap<>();

		final List<Long> attemptedGenerations = new CopyOnWriteArrayList<>();

		final Set<Long> activeGenerations = ConcurrentHashMap.newKeySet();

		final List<Long> closedGenerations = new CopyOnWriteArrayList<>();

		final List<String> journal = new CopyOnWriteArrayList<>();

		volatile int blockSubscribeCall = -1;

		volatile boolean blockedSubscribeSucceeds = true;

		final CountDownLatch subscribeEntered = new CountDownLatch(1);

		private final CountDownLatch subscribeGate = new CountDownLatch(1);

		volatile int throwSubscribeCall = -1;

		volatile long wakeBeforeReturnSeq = -1L;

		volatile long throwErrorOnCloseGeneration = -1L;

		volatile long wakeDuringCloseSeq = -1L;

		@Override
		public void publish(String runId, long upperBoundSeq, boolean terminal) {
			this.callbacks.values().forEach(callback -> callback.accept(upperBoundSeq));
		}

		@Override
		public Subscription subscribeHandle(String runId, long generation, LongConsumer onWake) {
			int call = this.subscribeCalls.incrementAndGet();
			this.attemptedGenerations.add(generation);
			this.journal.add("subscribe:" + generation);
			if (call == this.throwSubscribeCall) {
				this.journal.add("throw:" + generation);
				throw new IllegalStateException("模拟替换订阅异常");
			}
			if (call == this.blockSubscribeCall) {
				this.subscribeEntered.countDown();
				await(this.subscribeGate);
				if (!this.blockedSubscribeSucceeds) {
					this.journal.add("failed:" + generation);
					return null;
				}
			}
			this.callbacks.put(generation, onWake);
			this.activeGenerations.add(generation);
			this.journal.add("install:" + generation);
			long earlyWake = this.wakeBeforeReturnSeq;
			if (earlyWake >= 0L) {
				this.wakeBeforeReturnSeq = -1L;
				onWake.accept(earlyWake);
			}
			AtomicBoolean closed = new AtomicBoolean();
			return () -> {
				if (closed.compareAndSet(false, true)) {
					long wakeDuringClose = this.wakeDuringCloseSeq;
					if (wakeDuringClose >= 0L) {
						this.wakeDuringCloseSeq = -1L;
						LongConsumer callback = this.callbacks.get(generation);
						if (callback != null) {
							callback.accept(wakeDuringClose);
						}
					}
					this.closedGenerations.add(generation);
					this.activeGenerations.remove(generation);
					this.journal.add("close:" + generation);
					if (this.throwErrorOnCloseGeneration == generation) {
						this.throwErrorOnCloseGeneration = -1L;
						throw new AssertionError("模拟旧句柄 close Error");
					}
				}
			};
		}

		void releaseSubscribe() {
			this.subscribeGate.countDown();
		}

		void lose(long generation) {
			this.activeGenerations.remove(generation);
			this.journal.add("lost:" + generation);
		}

		void deliver(long generation, long upperBoundSeq) {
			LongConsumer callback = this.callbacks.get(generation);
			assertThat(callback).as("代次 %s 的订阅回调必须存在", generation).isNotNull();
			callback.accept(upperBoundSeq);
		}

		long lastInstalledGeneration() {
			return this.activeGenerations.stream().mapToLong(Long::longValue).max().orElse(-1L);
		}

		private static void await(CountDownLatch gate) {
			try {
				gate.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}

	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static class RecordingTarget implements FrameWakeListener.WakeTarget {

		final List<Long> wakes = new CopyOnWriteArrayList<>();

		final String name;

		RecordingTarget(String name) {
			this.name = name;
		}

		@Override
		public void onWake(String runId, long upperBoundSeq) {
			this.wakes.add(upperBoundSeq);
		}

	}

}
