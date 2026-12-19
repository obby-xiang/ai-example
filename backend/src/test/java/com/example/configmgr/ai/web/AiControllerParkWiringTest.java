package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.CancelledRunFinalizer;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.job.service.JobWatchdog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>park 批的 HTTP 接线</b>（AiController 侧，构造方式照既有 controller 用例：mock + 真线程池）。
 *
 * <h2>三件必须钉住的事</h2>
 * <ol>
 * <li><b>空写出器不再冒充活轮</b>：会话门判死只看<b>真实订阅</b>与<b>业务活动锚点</b>（读侧 touch）。
 * 旧实现把 {@code registry.find != null} 与 {@code ai:beat} 心跳当活证据 —— park 的轮既没有等待线程
 * 也没有心跳，却会因此永久 409；</li>
 * <li><b>挂起态 reattach 回放后收尾</b>：park 的轮没有驱动方，<b>仍在等人（有 PENDING 条目）</b>时
 * 连接不能悬着；条目已全部结算 ⇒ 连接保留（续跑在即，终帧要从这条连接到达）；</li>
 * <li><b>park 后主动 stop 能推动收敛</b>：{@code POST /cancel/{runId}} 对 SUSPENDED 轮触发一次
 * 死卡兜底派发（续跑侧看到取消标志 → 收敛 CANCELLED）。</li>
 * </ol>
 */
class AiControllerParkWiringTest {

	private static final String RUN_ID = "run-park-wiring";

	private static final String SESSION_ID = "s-park-wiring";

	private final AiProperties properties = new AiProperties();

	private final RunStore runStore = mock(RunStore.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final ConfirmGate confirmGate = mock(ConfirmGate.class);

	private final SseChatEmitter out = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final AiController controller = controller();

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void openIdentityScope() {
		// 重挂/取消都是 HTTP 数据面入口：生产里必然带身份，测试同样先建立身份作用域
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentityScope() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void emptyEmitterDoesNotKeepTheSessionBusyForever() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		when(this.runStore.lastActivityAtMs(RUN_ID)).thenReturn(0L);
		// 心跳很新（旧实现据此判活）：park 批不再把自写 ai:beat 当活证据
		when(this.runStore.lastEventAtMs(RUN_ID)).thenReturn(System.currentTimeMillis());
		when(this.runRegistry.hasLiveSubscriber(RUN_ID)).thenReturn(false);

		Object dead = ReflectionTestUtils.invokeMethod(this.controller, "isDeadRound", RUN_ID);

		assertThat(dead).as("没有真实订阅、业务活动早已超龄 ⇒ 判死（放行新发送），心跳不作数")
			.isEqualTo(Boolean.TRUE);
		verify(this.runRegistry).isRecycledIfIdle(RUN_ID);
	}

	@Test
	void liveSubscriberStillKeepsTheSessionBusy() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		when(this.runStore.lastActivityAtMs(RUN_ID)).thenReturn(0L);
		when(this.runRegistry.hasLiveSubscriber(RUN_ID)).thenReturn(true);

		Object dead = ReflectionTestUtils.invokeMethod(this.controller, "isDeadRound", RUN_ID);

		assertThat(dead).as("有人连着（真实订阅）⇒ 不得并发同会话两轮").isEqualTo(Boolean.FALSE);
	}

	@Test
	void suspendedReattachReplaysThenClosesWhenParkIsEnabled() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		// 仍在等人（还有 PENDING 条目）⇒ park 的收流语义成立；条目全部结算时连接必须保留
		// （覆盖在 AiControllerEventsParkCloseTest：续跑的终帧只能从这条连接到达）。
		when(this.runStore.pendings(RUN_ID)).thenReturn(List.of(pending(PendingToolCall.PENDING)));
		when(this.runRegistry.of(RUN_ID)).thenReturn(this.out);
		when(this.out.replayAndAttachWithStatus(any(), any(), anyBoolean()))
			.thenReturn(new SseChatEmitter.ReplayResult(3, false, false));
		when(this.out.completeSubscriptions()).thenReturn(1);

		ResponseEntity<?> response = this.controller.events(RUN_ID, null, null);

		assertThat(response.getStatusCode().value()).isEqualTo(200);
		verify(this.out, never()).replayTo(any(), any());
		verify(this.out).replayAndAttachWithStatus(any(), any(), anyBoolean());
		verify(this.out).completeSubscriptions();
	}

	@Test
	void cancelOfAParkedRunTriggersTheResumePath() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		when(this.confirmGate.triggerResumeForParked(RUN_ID))
			.thenReturn(new ConfirmGate.ResumeTrigger(true, "DISPATCHED", null));

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		assertThat(response.getBody()).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> body = (Map<String, Object>) response.getBody();
		assertThat(body).containsEntry("runId", RUN_ID)
			.containsEntry("cancelled", true)
			.containsEntry("resumeTriggered", true)
			.containsEntry("resumeOutcome", "DISPATCHED")
			.doesNotContainKeys("parkedResume", "cancelFinalize", "cancelKey", "redisFlagWritten",
				"wokeInProcess", "storedBy", "note");
		verify(this.confirmGate).triggerResumeForParked(RUN_ID);
	}

	/**
	 * <b>F3：运行中但驱动进程已死时，/cancel 不能只写旗标。</b>
	 *
	 * <p>写旗标之后没有任何进程内触发点（驱动线程已死 / 在别的实例），必须把取消收尾
	 * 交棒给 {@link CancelledRunFinalizer}（它重新取租、走既有 {@code cancelConfirmed}，
	 * 不驱动模型）。正常驱动内的取消路径（事件边界由驱动线程收尾）不受影响。
	 */
	@Test
	void cancelOfADeadRunningRoundHandsOffTheCancelFinalization() {
		RunSnapshot snapshot = snapshot(RunSnapshot.RUNNING);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		CancelledRunFinalizer finalizer = mock(CancelledRunFinalizer.class);
		when(finalizer.isHandedOff(RUN_ID, "REQUEST_CANCEL")).thenReturn(true);
		wireCancelFinalizer(this.controller, finalizer);

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		@SuppressWarnings("unchecked")
		Map<String, Object> body = (Map<String, Object>) response.getBody();
		assertThat(body).containsEntry("runId", RUN_ID)
			.containsEntry("cancelled", true)
			.containsEntry("runExists", true)
			.containsEntry("statusBeforeCancel", RunSnapshot.RUNNING)
			.doesNotContainKeys("parkedResume", "cancelFinalize", "cancelKey", "redisFlagWritten",
				"wokeInProcess", "storedBy", "note");
		verify(finalizer).isHandedOff(RUN_ID, "REQUEST_CANCEL");
	}

	@Test
	void cancelStatusProjectsOnlyBusinessFields() {
		RunSnapshot snapshot = snapshot(RunSnapshot.RUNNING);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		when(this.cancellations.status(RUN_ID)).thenReturn(Map.of(
			"runId", RUN_ID,
			"key", "ai:cancel:{1:101:run:" + RUN_ID + "}",
			"redisFlag", true,
			"localFlag", true,
			"degradedCancel", false,
			"cancelState", "CANCELLED",
			"degraded", false,
			"registered", true,
			"redisPolls", 7L));

		ResponseEntity<?> response = this.controller.cancelStatus(RUN_ID);

		assertThat(response.getBody()).isInstanceOf(com.example.configmgr.common.ApiResponse.class);
		Object data = ((com.example.configmgr.common.ApiResponse<?>) response.getBody()).getData();
		assertThat(data).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> projected = (Map<String, Object>) data;
		assertThat(projected).containsOnlyKeys("runId", "cancelState", "degraded")
			.containsEntry("runId", RUN_ID)
			.containsEntry("cancelState", "CANCELLED")
			.containsEntry("degraded", false);
	}

	/** 装配取消收尾交棒（旧实现没有该接线时保持未注入，对应用例必须因缺键而红）。 */
	private static void wireCancelFinalizer(AiController controller, CancelledRunFinalizer finalizer) {
		if (org.springframework.util.ReflectionUtils.findField(AiController.class, "cancelFinalizer") != null) {
			ReflectionTestUtils.setField(controller, "cancelFinalizer", finalizer);
		}
	}

	/**
	 * <b>F4：会话门判死也必须用严格读取口</b>。{@code isHeld} 吞异常返回 false 时，仍有租约的
	 * 活轮会被判死并强释放会话门（同一会话可并发两轮）；严格读取口的异常由 fail-closed 兜住。
	 */
	@Test
	void leaseProbeFailureDoesNotJudgeTheHeldRoundDead() {
		RunSnapshot snapshot = snapshot(RunSnapshot.SUSPENDED);
		when(this.runStore.get(RUN_ID)).thenReturn(snapshot);
		when(this.runStore.lastActivityAtMs(RUN_ID)).thenReturn(0L);
		com.example.configmgr.ai.run.LeaseService leases = mock(com.example.configmgr.ai.run.LeaseService.class);
		when(this.runStore.leaseService()).thenReturn(leases);
		when(this.runStore.runLeaseKey(RUN_ID)).thenReturn("ai:lease:run:{run:" + RUN_ID + "}");
		when(leases.isHeldStrict(anyString())).thenThrow(new IllegalStateException("redis down"));
		when(this.runRegistry.hasLiveSubscriber(RUN_ID)).thenReturn(false);

		Object dead = ReflectionTestUtils.invokeMethod(this.controller, "isDeadRound", RUN_ID);

		assertThat(dead).as("租约读不出来 ≠ 没人持有：不得释放会话门").isEqualTo(Boolean.FALSE);
		verify(this.runRegistry, never()).isRecycledIfIdle(RUN_ID);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private RunSnapshot snapshot(String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(status);
		snapshot.setUpdatedAtMs(System.currentTimeMillis() - 10 * 60 * 1000L);
		return snapshot;
	}

	@SuppressWarnings("unchecked")
	private AiController controller() {
		this.properties.getPark().setEnabled(true);
		AiAvailability availability = mock(AiAvailability.class);
		when(availability.isAvailable()).thenReturn(true);
		RedisAvailability redisAvailability = mock(RedisAvailability.class);
		when(redisAvailability.isAvailable()).thenReturn(true);
		when(this.cancellations.status(anyString())).thenReturn(Map.of("redisFlag", false, "localFlag", false));
		when(this.cancellations.cancel(anyString(), any()))
			.thenReturn(mock(CancellationRegistry.CancelResult.class));
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(8);
		executor.initialize();
		return new AiController(availability, providerOf(null), providerOf((ResumeService) null),
				providerOf((StartupResumeRunner) null), mock(ChatMemory.class),
				mock(SessionGate.class), this.confirmGate, this.runStore, this.runRegistry,
				this.cancellations, redisAvailability, executor, this.properties,
				mock(Environment.class), mock(JobWatchdog.class));
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> providerOf(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

	private static PendingToolCall pending(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-park-wiring-1");
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		return pending;
	}

}
