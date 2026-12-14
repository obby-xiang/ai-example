package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R4（B23L1 批②b）：<b>两个 ConfirmGate 实例共享同一 store</b>并发提交同一张卡的决策 ——
 * 恰一个 {@code ACCEPTED}、恰一个 {@code DUPLICATE}、{@code confirm_decision} 帧恰一次。
 *
 * <h2>为什么单进程锁不够</h2>
 * 决策的"读状态 → 判 PENDING → 改写 → 落库"过去只由 {@code submitLock} 串行化，而那是
 * <b>实例内</b>的锁：两个实例（两个 JVM / 两次请求落在不同实例）各读一次 {@code PENDING}，
 * 各自改写再落库 ⇒ 两次都成功、两帧回执、后写覆盖先写。Redis 侧唯一的原子判定点是
 * {@code ai:decided:<runId>} 的 {@code HSETNX}（批②a 建设施）：抢到 guard 的写者才是唯一写者。
 *
 * <p>本用例用"两个各自持锁的 gate 实例 + 同一份外置状态"把这条并发事实钉死；
 * {@link FirstTwoReadsBarrier} 让两个线程都先读到 {@code PENDING} 再继续，
 * 于是失效实现是<b>确定性红</b>（不是靠运气撞窗口）。
 *
 * <h2>实例面维度（M8 / DC-11 边界）</h2>
 * <ul>
 * <li><b>单实例即可达</b>：{@code duplicateFromAnotherInstance...}（顺序重复：第二读看到已决）、
 *     {@code walDecidedCardIsRepairedAndThenDriven}（WAL 补齐 + 驱动）；</li>
 * <li><b>必须是两个实例</b>：两条并发用例 —— 单实例只有一把 {@code submitLock}，双写窗口在锁内
 *     就被消除了，根本复现不出"两边都 accepted"；本类用两个 gate 实例（各自一把锁）+ 同一 store
 *     才让这条边界可见；</li>
 * <li><b>不覆盖</b>：真跨进程（两 JVM）的栅栏语义 —— 那是 harness 的事；本类证明的是
 *     "锁之外还有一层 guard"这个设计事实。</li>
 * </ul>
 */
class ConfirmGateDecisionAtomicTest {

	private static final String SESSION_ID = "s-atomic";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "atomic");

	private static final String TOOL_CALL_ID = "call-atomic";

	/** 两个提交线程都读到 PENDING 之后才允许继续（复现"双写窗口"；只在并发用例里武装）。 */
	private final FirstTwoReadsBarrier barrier = new FirstTwoReadsBarrier();

	/** 往返模式：{@code pending()} 返回深拷贝（与真实 Redis 的反序列化语义一致）。 */
	private final InMemoryRunStore store = new InMemoryRunStore(true) {

		@Override
		public PendingToolCall pendingRaw(String runId, String toolCallId) {
			// 写路径（submitFrontendResult）读的是原始条目，屏障就架在这里：
			// 让两个线程都先读到 PENDING，再各自去抢 guard，双写窗口才是确定性的。
			PendingToolCall pending = super.pendingRaw(runId, toolCallId);
			return ConfirmGateDecisionAtomicTest.this.barrier.armed()
					? ConfirmGateDecisionAtomicTest.this.barrier.hold(pending)
					: pending;
		}

	};

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final ClaimCoordinator claimCoordinator = mock(ClaimCoordinator.class);

	private final ClaimToken claimToken = new ClaimToken("owner-atomic", 1L, Instant.now().plusSeconds(300));

	/** 两个实例：各自一把 {@code submitLock}，共享同一份外置状态。 */
	private final ConfirmGate instanceA = gate();

	private final ConfirmGate instanceB = gate();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.claimCoordinator.tryClaim(any())).thenReturn(Optional.of(this.claimToken));
		when(this.claimCoordinator.release(anyString(), any(ClaimToken.class))).thenReturn(true);
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	@Test
	void frontendResultFromTwoInstancesAlsoEmitsOneFrameOnly() throws Exception {
		seedSuspendedCard(PendingToolCall.KIND_FRONTEND);
		CyclicBarrier start = new CyclicBarrier(2);
		AtomicReference<ConfirmGate.Submission> first = new AtomicReference<>();
		AtomicReference<ConfirmGate.Submission> second = new AtomicReference<>();
		Thread a = submitter(this.instanceA, start, first, "{\"value\":\"x\"}");
		Thread b = submitter(this.instanceB, start, second, "{\"value\":\"x\"}");

		this.barrier.arm();
		a.start();
		b.start();
		a.join(5_000);
		b.join(5_000);

		assertThat(List.of(first.get().outcome(), second.get().outcome()))
			.as("回灌与决策同一套 guard 口径（submitFrontendResult 同构接入）")
			.containsExactlyInAnyOrder(ConfirmGate.Outcome.ACCEPTED, ConfirmGate.Outcome.DUPLICATE);
		verify(this.emitter, times(1)).frontendToolResult(any(PendingToolCall.class), anyString());
		assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.FRONTEND_RESULT);
	}

	// ── 落库结论唯一且稳定 ──────────────────────────────────────────────

	// ───────────────────────── helpers ─────────────────────────

	private void seedSuspendedCard(String kind) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		// dead-card resume 按快照记录身份打开作用域；快照 0/0 会让内部 resume/LocalRunKey 缺身份。
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		this.store.save(snapshot);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(TOOL_CALL_ID);
		pending.setName(PendingToolCall.KIND_FRONTEND.equals(kind) ? "generative_form" : "start_publish");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(kind);
		pending.setStatus(PendingToolCall.PENDING);
		this.store.seedPending(RUN_ID, pending);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
	}

	/** 两个实例都只装配到 8 参兼容构造器（本用例锁的是决策原子性，不是租约）。 */
	private ConfirmGate gate() {
		ConfirmGate created = new ConfirmGate(this.store, this.registry, new AiProperties(), this.cancellations,
				this.beacon, List.of(), Runnable::run);
		created.setClaimCoordinator(this.claimCoordinator);
		return created;
	}

	private Thread submitter(ConfirmGate gate, CyclicBarrier start, AtomicReference<ConfirmGate.Submission> sink,
			String result) {
		return new Thread(() -> {
			await(start);
			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
				sink.set(GateCalls.submit(gate, RUN_ID, TOOL_CALL_ID, result, "http-post"));
			}
		}, "r4-frontend");
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(5, TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			throw new IllegalStateException("并发屏障失效", ex);
		}
	}

	/** 前两次 {@code pending()} 读互相等待：两边都拿到了 PENDING 副本才继续。 */
	static final class FirstTwoReadsBarrier {

		private final AtomicInteger calls = new AtomicInteger();

		private final CountDownLatch both = new CountDownLatch(2);

		private volatile boolean armed;

		void arm() {
			this.armed = true;
		}

		boolean armed() {
			return this.armed;
		}

		PendingToolCall hold(PendingToolCall pending) {
			if (this.calls.incrementAndGet() <= 2) {
				this.both.countDown();
				try {
					if (!this.both.await(2, TimeUnit.SECONDS)) {
						throw new IllegalStateException("两个提交线程未在 2s 内都完成首次读");
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("并发屏障被中断", ex);
				}
			}
			return pending;
		}

	}

}
