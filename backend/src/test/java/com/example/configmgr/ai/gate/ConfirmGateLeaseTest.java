package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 确认门与续跑权租约的接线（设计稿 §2.2）。
 *
 * <p>新模型下未决等待即 park，进程内不再持有等待闸门；本类保留与租约/park 出口相关的有效用例：
 * <ul>
 * <li>取租失败（Redis 不可用 / {@code ACCEPTED}+null lease）不发请求帧、不续租；</li>
 * <li>请求置位失败时按创建权归还租约（重入租约不得误还）；</li>
 * <li>取消出口当场还租；</li>
 * <li>park 退出按创建者句柄还租，失败/结果未知失败关闭；不得抢/删其他实例的租约。</li>
 * </ul>
 *
 * <p>租约侧用真实 {@link LeaseService} + {@link FakeLeaseRedis}（②a 的测试底座）：
 * epoch 单调、脚本语义、TTL 到期后重抢都是真跑的，不是打桩自证。
 *
 * <h2>实例面维度（M8 / DC-11 边界）</h2>
 * 本类用<b>两个 {@link LeaseService}（inst-a / inst-b）共享同一份 {@link FakeLeaseRedis}</b>
 * 模拟双实例：进程内视图彼此独立、Redis 键面共享 —— 这正是本专项关心的那一层。
 * 真跨进程的调度时序、网络分区、Redis 主从切换属 DC-11 的双实例/演练边界，不在单测里假装。
 */
class ConfirmGateLeaseTest {

	private static final String SESSION_ID = "s-lease";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "lease");

	private static final String TOOL_CALL_ID = "call-lease";

	private static final String OTHER_TOOL_CALL_ID = "call-lease-2";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

	/** 本实例（gate 所在进程）的租约设施。 */
	private final LeaseService leases = new LeaseService(this.fake.redis, this.properties, this.renewScheduler,
			"inst-a");

	/** 另一实例的租约设施（只共享 Redis，不共享进程内视图）。 */
	private final LeaseService otherLeases = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-b");

	/** 外置状态：租约薄口委托给上面的真实设施（fence 写 / heldRunEpoch 与之同源）。 */
	private final InMemoryRunStore store = new InMemoryRunStore(true);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final List<Runnable> dispatched = Collections.synchronizedList(new ArrayList<>());

	private final FakeRetryScheduler retry = new FakeRetryScheduler();

	/** G9：另一实例在这套 harness 里的两个进程内面（各自独立的派发队列与重试调度器）。 */
	private final List<Runnable> dispatchedOnB = Collections.synchronizedList(new ArrayList<>());

	private final FakeRetryScheduler retryOnB = new FakeRetryScheduler();

	private final ConfirmGate gate;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	ConfirmGateLeaseTest() {
		this.store.useLeaseFacility(this.leases);
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), this.dispatched::add, this.leases, this.retry);
	}

	@BeforeEach
	void stubCommon() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(eq(RUN_ID), any())).thenReturn(() -> {
		});
	}

	@Test
	void unavailableLeaseDoesNotEmitAnAwaitRequest() {
		this.properties.getPark().setEnabled(true);
		seedSuspended(PendingToolCall.PENDING);
		PendingToolCall entry = pendingEntry(PendingToolCall.PENDING);
		this.fake.goDown();

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.gate.awaitDecision(RUN_ID, entry))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class)
			.extracting("code")
			.isEqualTo(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE);

		verify(this.emitter, never()).confirmRequest(any(PendingToolCall.class));
		assertThat(entry.getReq()).isNotEqualTo(true);
		assertThat(entry.getReqAtMs()).isZero();
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getReq()).isNotEqualTo(true);
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getReqAtMs()).isZero();
		assertThat(this.renewScheduler.activeCount()).isZero();
	}

	@Test
	void acquiredNullLeaseDoesNotEmitAnAwaitRequest() {
		LeaseService emptyLease = new LeaseService(this.fake.redis, this.properties, this.renewScheduler, "inst-a") {
			@Override
			public AcquireResult acquireFenced(String key, String fenceKey, Duration ttl, String owner) {
				return new AcquireResult(AcquireOutcome.ACQUIRED, null, true);
			}
		};
		this.store.useLeaseFacility(emptyLease);
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(), this.dispatched::add, emptyLease, this.retry);
		this.properties.getPark().setEnabled(true);
		seedSuspended(PendingToolCall.PENDING);
		PendingToolCall entry = pendingEntry(PendingToolCall.PENDING);

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.awaitDecision(RUN_ID, entry))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);

		verify(this.emitter, never()).confirmRequest(any(PendingToolCall.class));
		assertThat(entry.getReq()).isNotEqualTo(true);
		assertThat(entry.getReqAtMs()).isZero();
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getReq()).isNotEqualTo(true);
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getReqAtMs()).isZero();
	}

	@Test
	void awaitRequestMarkFailureReleasesTheLeaseCreatedHere() {
		InMemoryRunStore failingStore = new InMemoryRunStore(true) {
			@Override
			public PendingToolCall markRequestEmitted(String runId, String toolCallId, long atMs) {
				throw new IllegalStateException("mark failed");
			}
		};
		failingStore.useLeaseFacility(this.leases);
		ConfirmGate gate = new ConfirmGate(failingStore, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(), this.dispatched::add, this.leases, this.retry);
		seedSuspended(failingStore);
		PendingToolCall entry = pendingEntry(PendingToolCall.PENDING);

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.awaitDecision(RUN_ID, entry))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("mark failed");

		assertThat(this.fake.scriptDeletes.get()).as("本次创建的租约必须归还").isEqualTo(1);
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isNull();
		assertThat(entry.getReq()).isNotEqualTo(true);
		assertThat(entry.getReqAtMs()).isZero();
		assertThat(failingStore.pending(RUN_ID, TOOL_CALL_ID).getReq()).isNotEqualTo(true);
		assertThat(failingStore.pending(RUN_ID, TOOL_CALL_ID).getReqAtMs()).isZero();
		verify(this.emitter, never()).confirmRequest(any(PendingToolCall.class));
	}

	@Test
	void awaitRequestMarkFailureDoesNotReleaseAReentrantLease() {
		InMemoryRunStore failingStore = new InMemoryRunStore(true) {
			@Override
			public PendingToolCall markRequestEmitted(String runId, String toolCallId, long atMs) {
				throw new IllegalStateException("mark failed");
			}
		};
		java.util.concurrent.atomic.AtomicInteger acquisitions = new java.util.concurrent.atomic.AtomicInteger();
		LeaseService countingLeases = new LeaseService(this.fake.redis, this.properties, this.renewScheduler, "inst-a") {
			@Override
			public AcquireResult acquireFenced(String key, String fenceKey, Duration ttl, String owner) {
				acquisitions.incrementAndGet();
				return super.acquireFenced(key, fenceKey, ttl, owner);
			}
		};
		failingStore.useLeaseFacility(countingLeases);
		ConfirmGate gate = new ConfirmGate(failingStore, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(), this.dispatched::add, countingLeases, this.retry);
		seedSuspended(failingStore);
		failingStore.tryAcquireRunLease(RUN_ID).orElseThrow();
		PendingToolCall entry = pendingEntry(PendingToolCall.PENDING);

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> gate.awaitDecision(RUN_ID, entry))
			.isInstanceOf(IllegalStateException.class)
			.hasMessage("mark failed");

		assertThat(acquisitions.get()).as("标记请求前必须先完成重入取租").isEqualTo(2);
		assertThat(this.fake.scriptDeletes.get()).as("重入租约不属于本次调用，不得归还").isZero();
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isNotNull();
		assertThat(entry.getReq()).isNotEqualTo(true);
		assertThat(entry.getReqAtMs()).isZero();
		assertThat(failingStore.pending(RUN_ID, TOOL_CALL_ID).getReq()).isNotEqualTo(true);
		assertThat(failingStore.pending(RUN_ID, TOOL_CALL_ID).getReqAtMs()).isZero();
		verify(this.emitter, never()).confirmRequest(any(PendingToolCall.class));
	}

	/**
	 * 取消是<b>另一种</b>出口：整轮被终止（{@code done{cancelled:true}}），本线程不再驱动，
	 * 所以当场还租是对的（报告理由见收口报告）。本用例把这条差异锁住，
	 * 防止"把 C1 的修法照抄到取消路径"变成"取消后还占着续跑权"。
	 */
	@Test
	void cancelStillReleasesTheLeaseBecauseTheRunTerminates() throws Exception {
		seedSuspended(PendingToolCall.PENDING);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		PendingToolCall entry = pendingEntry(PendingToolCall.PENDING);
		Thread waiter = new Thread(() -> this.gate.awaitDecision(RUN_ID, entry), "c1-cancel");
		waiter.setDaemon(true);
		waiter.start();
		// 取消是"加速通道"：进入等待即被 isCancelled 拦下
		waiter.join(5_000L);

		assertThat(waiter.isAlive()).isFalse();
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).as("本轮终止 ⇒ 还租").isNull();
		assertThat(this.store.heldRunEpoch(RUN_ID)).isZero();
		assertThat(this.renewScheduler.activeCount()).as("不再续租").isZero();
	}

	/** 创建者句柄在、但归还失败/结果未知 ⇒ 不得带着"谁在驱动"不明的租约进入 park（失败关闭）。 */
	@Test
	void parkExitReleaseFailureFailsClosed() {
		this.properties.getPark().setEnabled(true);
		LeaseService refusing = new LeaseService(this.fake.redis, this.properties, this.renewScheduler, "inst-a") {
			@Override
			public boolean isReleased(LeaseService.Lease lease) {
				return false;
			}
		};
		this.store.useLeaseFacility(refusing);
		seedSuspended(PendingToolCall.PENDING);
		this.store.tryAcquireRunLease(RUN_ID).orElseThrow();
		ConfirmGate failingGate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(), this.dispatched::add, refusing, this.retry);

		org.assertj.core.api.Assertions
			.assertThatThrownBy(() -> failingGate.awaitDecision(RUN_ID, pendingEntry(PendingToolCall.PENDING)))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).as("不得假装已归还").isNotNull();
	}

	/**
	 * creator 句柄已不在、但等待方自己仍有创建权（{@code created=true}）：直接按本句柄归还；
	 * 失败/结果未知必须失败关闭 —— 不得正常 park，也不得伪造创建权。
	 */
	@Test
	void parkExitFailsClosedWhenTheCreatorHandleIsGoneButTheWaiterStillOwnsCreation() throws Exception {
		this.properties.getPark().setEnabled(true);
		seedSuspended(PendingToolCall.PENDING);
		java.util.concurrent.atomic.AtomicBoolean applied = new java.util.concurrent.atomic.AtomicBoolean();
		when(this.cancellations.onCancel(eq(RUN_ID), any())).thenAnswer(invocation -> {
			if (applied.compareAndSet(false, true)) {
				long epoch = this.store.heldRunEpoch(RUN_ID);
				this.fake.dropKey(this.store.runLeaseKey(RUN_ID));
				assertThat(this.leases.verifyHeld(this.store.runLeaseKey(RUN_ID), epoch))
					.as("丢掉键并让进程内视图一起丢失（creator 句柄不可再取）")
					.isEqualTo(LeaseService.Hold.LOST);
			}
			return (AutoCloseable) () -> {
			};
		});

		AtomicReference<Throwable> parked = parkUntilRunParked();

		assertThat(parked.get()).isInstanceOf(AiStateUnavailableException.class);
	}

	/** 跨实例有效租约不得被 park 退出强抢/删除。 */
	@Test
	void parkExitDoesNotTouchAValidLeaseHeldByAnotherInstance() throws Exception {
		this.properties.getPark().setEnabled(true);
		seedSuspended(PendingToolCall.PENDING);
		long heldByOther = this.otherLeases
			.tryAcquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
					this.properties.getLease().getTtl())
			.orElseThrow()
			.epoch();

		AtomicReference<Throwable> parked = parkUntilRunParked();

		assertThat(parked.get()).isInstanceOf(RunParkedException.class);
		assertThat(this.fake.scriptDeletes.get()).as("别人那一任不得强抢/删除").isZero();
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isEqualTo(heldByOther + "|inst-b");
	}

	// ───────────────────────── helpers ─────────────────────────

	/** 在 park 模式下把等待方跑到 {@link RunParkedException} 出口，返回它看到的异常。 */
	private AtomicReference<Throwable> parkUntilRunParked() throws InterruptedException {
		AtomicReference<Throwable> parked = new AtomicReference<>();
		Thread waiter = new Thread(() -> {
			try {
				this.gate.awaitDecision(RUN_ID, pendingEntry(PendingToolCall.PENDING));
			}
			catch (Throwable error) {
				parked.set(error);
			}
		}, "lease-handoff-park");
		waiter.setDaemon(true);
		waiter.start();
		waiter.join(5_000L);
		assertThat(waiter.isAlive()).as("park 必须交还线程").isFalse();
		return parked;
	}

	private void seedSuspended(String status) {
		seedSuspended(status, PendingToolCall.KIND_CONFIRM, "start_publish");
	}

	private void seedSuspended(String status, String kind, String name) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		PendingToolCall entry = pendingEntry(status);
		entry.setKind(kind);
		entry.setName(name);
		this.store.seedPending(RUN_ID, entry);
	}

	private void seedSuspended(InMemoryRunStore target) {
		RunSnapshot snapshot = target.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		target.save(snapshot);
		target.seedPending(RUN_ID, pendingEntry(PendingToolCall.PENDING));
	}

	private void seedPending(String toolCallId, String status) {
		PendingToolCall pending = pendingEntry(status);
		pending.setToolCallId(toolCallId);
		this.store.seedPending(RUN_ID, pending);
	}

	private static PendingToolCall pendingEntry(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(TOOL_CALL_ID);
		pending.setName("start_publish");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(status);
		return pending;
	}

	private void drainDispatch() {
		synchronized (this.dispatched) {
			this.dispatched.forEach(Runnable::run);
			this.dispatched.clear();
		}
	}

	/** 可控的一次性延迟重试调度替身（真 35s 只能靠 sleep，慢且不稳）。 */
	static final class FakeRetryScheduler implements ConfirmGate.RetryScheduler {

		int scheduled;

		Duration delay;

		private final List<Runnable> tasks = new ArrayList<>();

		@Override
		public AutoCloseable schedule(Runnable task, Duration delay) {
			this.scheduled++;
			this.delay = delay;
			this.tasks.add(task);
			return () -> {
			};
		}

		void runAll() {
			List<Runnable> copy;
			synchronized (this.tasks) {
				copy = new ArrayList<>(this.tasks);
				this.tasks.clear();
			}
			copy.forEach(Runnable::run);
		}

	}


}
