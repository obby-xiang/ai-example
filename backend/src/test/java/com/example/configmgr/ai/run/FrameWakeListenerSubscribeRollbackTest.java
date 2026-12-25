package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>首订失败保留非空目标，等待既有 reattach 重试</b>：失败方与在途方一起留在桶里，
 * 不丢 registration；后续单飞安装成功只建立一个有效句柄并补投合并上界；目标已空时清理空桶。
 */
class FrameWakeListenerSubscribeRollbackTest {

	private static final String RUN_ID = "run-subscribe-rollback";

	private final GenerationWakeBus bus = new GenerationWakeBus();

	private static final TenantUser TENANT = new TenantUser(1L, 101L);

	private final FrameWakeListener listener = new FrameWakeListener(this.bus);

	private boolean register(String runId, FrameWakeListener.WakeTarget target) {
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return this.listener.isRegistered(runId, target);
		}
	}

	private int targetCount() {
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(TENANT.tenantId(), TENANT.userId())) {
			return this.listener.targetCount(TENANT, RUN_ID);
		}
	}

	@Test
	void aFailedInitialSubscribeRetainsTargetsAndAllowsTheNextCallToInstallOneSubscription() throws Exception {
		this.bus.blockSubscribeCall = 1;
		this.bus.blockedSubscribeSucceeds = false;
		RecordingTarget owner = new RecordingTarget();
		AtomicBoolean ownerResult = new AtomicBoolean();
		Thread submitting = new Thread(() -> ownerResult.set(register(RUN_ID, owner)),
				"subscribe-owner");
		submitting.start();
		assertThat(this.bus.subscribeEntered.await(5, TimeUnit.SECONDS)).as("订阅必须已经进入总线").isTrue();

		RecordingTarget late = new RecordingTarget();
		AtomicBoolean lateResult = new AtomicBoolean();
		Thread joining = new Thread(() -> lateResult.set(register(RUN_ID, late)), "subscribe-late");
		joining.start();
		joining.join(TimeUnit.SECONDS.toMillis(1));

		assertThat(joining.isAlive()).as("在途登记不得阻塞").isFalse();
		assertThat(lateResult.get()).as("未确认 ⇒ false").isFalse();
		assertThat(targetCount()).as("在途目标已保留").isEqualTo(2);

		this.bus.releaseSubscribe();
		submitting.join(TimeUnit.SECONDS.toMillis(5));

		assertThat(ownerResult.get()).as("订阅失败 ⇒ 发起方拿到 false").isFalse();
		assertThat(targetCount()).as("首订失败保留非空目标").isEqualTo(2);
		assertThat(this.listener.registrationCount()).as("失败不得丢 registration").isEqualTo(2);
		assertThat(this.listener.subscribedRuns()).as("尚未订阅成功").isZero();
		assertThat(this.bus.subscribed(RUN_ID)).as("总线上不得有订阅").isFalse();

		RecordingTarget later = new RecordingTarget();
		assertThat(register(RUN_ID, later)).as("保留目标后用既有 attach 重试安装成功").isTrue();
		assertThat(this.bus.subscribeCalls.get()).as("首次失败 + 重试安装 = 两次订阅尝试").isEqualTo(2);
		assertThat(this.bus.subscribed(RUN_ID)).isTrue();
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);
		assertThat(targetCount()).as("原目标与重试目标都在").isEqualTo(3);
		this.bus.inject(RUN_ID, 42L);
		assertThat(owner.wakes).containsExactly(42L);
		assertThat(late.wakes).containsExactly(42L);
		assertThat(later.wakes).containsExactly(42L);
	}

	@Test
	void anInitialSubscribeExceptionRetainsTargetsAndAwaitsRetry() throws Exception {
		this.bus.blockSubscribeCall = 1;
		this.bus.blockedSubscribeSucceeds = false;
		this.bus.blockedSubscribeThrows = true;
		RecordingTarget target = new RecordingTarget();
		AtomicBoolean result = new AtomicBoolean(true);
		Thread submitting = new Thread(() -> result.set(register(RUN_ID, target)), "subscribe-throws");
		submitting.start();
		assertThat(this.bus.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		this.bus.releaseSubscribe();
		submitting.join(TimeUnit.SECONDS.toMillis(5));

		assertThat(result.get()).isFalse();
		assertThat(targetCount()).isEqualTo(1);
		assertThat(this.listener.registrationCount()).isEqualTo(1);
		assertThat(this.listener.subscribedRuns()).isZero();
		assertThat(this.bus.subscribed(RUN_ID)).isFalse();

		assertThat(register(RUN_ID, target)).as("异常失败后下一次登记必须可重试安装").isTrue();
		assertThat(this.bus.subscribeCalls.get()).isEqualTo(2);
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);
		this.bus.inject(RUN_ID, 7L);
		assertThat(target.wakes).containsExactly(7L);
	}

	@Test
	void nullInitialSubscribeRetainsLateMergedUpperAndFlushesOnceAfterRetry() throws Exception {
		this.bus.blockSubscribeCall = 1;
		this.bus.blockedSubscribeSucceeds = false;
		RecordingTarget target = new RecordingTarget();
		AtomicBoolean result = new AtomicBoolean(true);
		Thread submitting = new Thread(() -> result.set(register(RUN_ID, target)), "subscribe-null-upper");
		submitting.start();
		assertThat(this.bus.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		this.bus.injectIntoCurrentAttempt(55L);
		this.bus.releaseSubscribe();
		submitting.join(TimeUnit.SECONDS.toMillis(5));

		assertThat(result.get()).isFalse();
		assertThat(targetCount()).isEqualTo(1);
		assertThat(this.listener.registrationCount()).isEqualTo(1);
		assertThat(this.listener.subscribedRuns()).isZero();
		assertThat(this.bus.activeSubscriptionCount()).isZero();
		assertThat(target.wakes).isEmpty();

		assertThat(register(RUN_ID, target)).as("首订 null 保留后用既有路径重试成功").isTrue();
		assertThat(this.bus.subscribeCalls.get()).isEqualTo(2);
		assertThat(this.bus.activeSubscriptionCount()).as("最终仅一个有效订阅").isEqualTo(1);
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);
		assertThat(target.wakes).as("保留的合并上界在重试安装成功后补投一次").containsExactly(55L);
		this.bus.inject(RUN_ID, 60L);
		assertThat(target.wakes).containsExactly(55L, 60L);
	}

	@Test
	void exceptionInitialSubscribeRetainsLateMergedUpperAndFlushesOnceAfterRetry() throws Exception {
		this.bus.blockSubscribeCall = 1;
		this.bus.blockedSubscribeSucceeds = false;
		this.bus.blockedSubscribeThrows = true;
		RecordingTarget target = new RecordingTarget();
		AtomicBoolean result = new AtomicBoolean(true);
		Thread submitting = new Thread(() -> result.set(register(RUN_ID, target)), "subscribe-exception-upper");
		submitting.start();
		assertThat(this.bus.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		this.bus.injectIntoCurrentAttempt(66L);
		this.bus.releaseSubscribe();
		submitting.join(TimeUnit.SECONDS.toMillis(5));

		assertThat(result.get()).isFalse();
		assertThat(targetCount()).isEqualTo(1);
		assertThat(this.listener.registrationCount()).isEqualTo(1);
		assertThat(this.listener.subscribedRuns()).isZero();
		assertThat(this.bus.activeSubscriptionCount()).isZero();
		assertThat(target.wakes).isEmpty();

		assertThat(register(RUN_ID, target)).as("首订异常保留后用既有路径重试成功").isTrue();
		assertThat(this.bus.subscribeCalls.get()).isEqualTo(2);
		assertThat(this.bus.activeSubscriptionCount()).as("最终仅一个有效订阅").isEqualTo(1);
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);
		assertThat(target.wakes).as("保留的合并上界在重试安装成功后补投一次").containsExactly(66L);
		this.bus.inject(RUN_ID, 77L);
		assertThat(target.wakes).containsExactly(66L, 77L);
	}

	@Test
	void unregisteringAllTargetsDuringAFailedInitialSubscribeLeavesNoEmptyBucket() throws Exception {
		this.bus.blockSubscribeCall = 1;
		this.bus.blockedSubscribeSucceeds = false;
		RecordingTarget target = new RecordingTarget();
		AtomicBoolean result = new AtomicBoolean(true);
		Thread submitting = new Thread(() -> result.set(register(RUN_ID, target)), "subscribe-empty");
		submitting.start();
		assertThat(this.bus.subscribeEntered.await(5, TimeUnit.SECONDS)).isTrue();
		this.listener.unregister(RUN_ID, target);
		assertThat(targetCount()).isZero();
		assertThat(this.listener.registrationCount()).isZero();

		this.bus.releaseSubscribe();
		submitting.join(TimeUnit.SECONDS.toMillis(5));
		assertThat(result.get()).isFalse();
		assertThat(targetCount()).isZero();
		assertThat(this.listener.registrationCount()).isZero();
		assertThat(this.listener.subscribedRuns()).isZero();
		assertThat(this.bus.subscribed(RUN_ID)).isFalse();
	}

	private static final class RecordingTarget implements FrameWakeListener.WakeTarget {

		final List<Long> wakes = new CopyOnWriteArrayList<>();

		@Override
		public void onWake(String runId, long upperBoundSeq) {
			this.wakes.add(upperBoundSeq);
		}

	}

}
