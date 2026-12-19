package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Task 2：驱动代次令牌（beginDrive 返回当前代次）与同代次结束（endDrive）的保活恢复语义。
 */
class SseChatEmitterDriveLifecycleTest {

	private static final String RUN_ID = "run-drive-lifecycle";

	private static final String SESSION_ID = "s-drive-lifecycle";

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private static final long BEAT_MS = 15L;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final InMemoryFrameStore frames = new InMemoryFrameStore();

	private final List<ScheduledFuture<?>> keepaliveTasks = new CopyOnWriteArrayList<>();

	private ScheduledThreadPoolExecutor scheduler;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId());
		this.scheduler = spy(new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread = new Thread(runnable, "drive-lifecycle-test");
			thread.setDaemon(true);
			return thread;
		}));
		doAnswer(invocation -> {
			ScheduledFuture<?> future = (ScheduledFuture<?>) invocation.callRealMethod();
			this.keepaliveTasks.add(future);
			return future;
		}).when(this.scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(IDENTITY.tenantId());
		snapshot.setUserId(IDENTITY.userId());
		snapshot.setModelId("test-model");
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
		this.scheduler.shutdownNow();
	}

	@Test
	void beginDriveReturnsIncreasingGenerationAndSuppressesAttachKeepalive() throws Exception {
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> keepaliveActive(), "attach 后本地保活应运行");

		long first = out.beginDrive();
		long second = out.beginDrive();
		assertThat(first).as("首次驱动代次从 1 起").isEqualTo(1L);
		assertThat(second).as("每次 beginDrive 自增").isEqualTo(2L);
		await(() -> !keepaliveActive(), "成为驱动方后停止本地保活");
		Thread.sleep(BEAT_MS * 3);
		assertThat(heartbeats(wire)).as("驱动方不发送本地保活心跳").isZero();

		out.endDrive(second);
		await(() -> keepaliveActive(), "匹配代次退出后恢复本地保活");
		await(() -> heartbeats(wire) > 0, "恢复后收到本地保活心跳");
	}

	@Test
	void staleEndDriveDoesNotClearANewerDrive() throws Exception {
		SseChatEmitter out = emitter();
		long stale = out.beginDrive();
		long newer = out.beginDrive();
		out.endDrive(stale);

		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		Thread.sleep(BEAT_MS * 4);
		assertThat(keepaliveActive()).as("旧代次结束不得清新驱动的驱动态").isFalse();
		assertThat(heartbeats(wire)).as("仍为驱动方 ⇒ 不发本地保活").isZero();

		out.endDrive(newer);
		await(() -> keepaliveActive(), "新驱动匹配退出后恢复本地保活");
		await(() -> heartbeats(wire) > 0, "恢复后收到本地保活心跳");
	}

	@Test
	void matchingEndDriveRestoresAttachKeepaliveWithoutAdvancingGenerationOrTerminalGrace() throws Exception {
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> keepaliveActive(), "attach 后本地保活应运行");

		long token = out.beginDrive();
		await(() -> !keepaliveActive(), "驱动入口停止本地保活");
		out.endDrive(token);
		await(() -> keepaliveActive(), "同代次退出恢复本地保活");
		await(() -> heartbeats(wire) > 0, "恢复后收到本地保活心跳");

		long next = out.beginDrive();
		assertThat(next).as("endDrive 不递增代次").isEqualTo(token + 1L);

		out.complete();
		out.endDrive(next);
		Thread.sleep(BEAT_MS * 3);
		assertThat(keepaliveActive()).as("终态后同代次退出不得复活保活").isFalse();
		int settled = heartbeats(wire);
		Thread.sleep(BEAT_MS * 3);
		assertThat(heartbeats(wire)).as("终态后不再有本地心跳").isEqualTo(settled);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private SseChatEmitter emitter() {
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, this.frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
		out.enableAttachKeepalive(this.scheduler, BEAT_MS);
		return out;
	}

	private boolean keepaliveActive() {
		return this.keepaliveTasks.stream().anyMatch(future -> !future.isCancelled() && !future.isDone());
	}

	private static int heartbeats(FrameWire wire) {
		List<Map<String, Object>> frames = wire.frames();
		return (int) frames.stream().filter(frame -> "heartbeat".equals(frame.get("type"))).count();
	}

	private static void await(BooleanSupplier condition, String description) throws Exception {
		long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(3);
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			Thread.sleep(5L);
		}
		throw new AssertionError("等待超时：" + description);
	}

}
