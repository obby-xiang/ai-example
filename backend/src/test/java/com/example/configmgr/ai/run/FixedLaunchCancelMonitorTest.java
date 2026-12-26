package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 固定收尾的本地取消竞态闭环（K3 终审阻断）：{@code CancellationRegistry} 的本地取消置位与监听者通知
 * 必须和固定收尾（{@code finishFixedLaunchSuccess} / {@code cancelTerminal} / {@code finishSuccess}）
 * 共用 {@link CancelledRunFinalizer#finalizeMonitor(String)} 的 per-run 监视器。
 *
 * <p>本类用确定性同步（latch + 线程状态）复现 K3 指出的交错：固定收尾线程在第一次
 * {@code isCancelledBeforeSuccess} 返回之后、{@code out.delta} 之前被暂停，取消线程在此刻执行
 * {@code CancellationRegistry.cancel}。旧实现（注册表不取 monitor）会让取消线程在固定 delta 前完成置位，
 * 产生“固定成功 delta + CANCELLED/done{cancelled:true}”伪组合；新实现中取消线程被同一 monitor 阻塞，
 * 直到固定收尾临界区结束，结果是“成功先到”的完整 DONE（固定句恰一次，无 cancelled done）。
 */
class FixedLaunchCancelMonitorTest {

	private static final String RUN_ID = "run-fixed-launch-cancel-monitor";

	private static final String SESSION_ID = "s-fixed-launch-cancel-monitor";

	private static final String FIXED_REPLY = "导出作业已提交，进度请在当前页面查看。";

	private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "ci-stub", "http://localhost",
			"/chat/completions", "k", null, null, this.chatModel, mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ValueOperations<String, String> redisValues = mock(ValueOperations.class);

	private final CancellationRegistry cancellations = new CancellationRegistry(this.redis, this.properties);

	private final CancelledRunFinalizer finalizer;

	private final ResilientChatService service;

	private RequestContextUtils.SafeCloseable identity;

	FixedLaunchCancelMonitorTest() {
		@SuppressWarnings("unchecked")
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		this.finalizer = new CancelledRunFinalizer(provider, Runnable::run, this.properties);
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, null);
	}

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.redis.opsForValue()).thenReturn(this.redisValues);
		when(this.redisValues.get(anyString())).thenReturn(null);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
		when(this.providerRegistry.target(any(), eq("ci-stub"))).thenReturn(Optional.of(
				new AiConfigService.ChatTarget(new AiConfigService.ResolvedProvider(null, "prov", "http://localhost",
						"/chat/completions", "ci-stub", "", "fp", false), "ci-stub")));
		when(this.providerRegistry.forFrozenRequest(any(), eq("ci-stub"), any(), any(), anyBoolean(), any()))
			.thenReturn(this.runtime);
		this.service.setCancelFinalizer(this.finalizer);
		wireCancellationRegistryMonitor(this.cancellations, this.finalizer);
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), eq(500)))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.transcript.isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(true);
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("ci-stub");
		snapshot.setLanguage("ZH");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		List<Message> history = new ArrayList<>();
		history.add(new SystemMessage("SYSTEM"));
		history.add(new UserMessage("请启动"));
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setInFlightToolCalls(new ArrayList<>());
		this.store.save(snapshot);
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	// ── 服务级：固定收尾持 monitor 期间，本地取消不得置位 ─────────────────────────

	@Test
	void fixedLaunchSuccessHoldsRunMonitorSoLocalCancelCannotLandBetweenCheckAndDelta() throws Exception {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new AssertionError("固定收尾不得发起模型流")));

		Object monitor = this.finalizer.finalizeMonitor(RUN_ID);
		CopyOnWriteArrayList<String> order = new CopyOnWriteArrayList<>();
		AtomicBoolean cancelListenerFired = new AtomicBoolean(false);
		this.cancellations.onCancel(RUN_ID, () -> {
			cancelListenerFired.set(true);
			order.add("cancel:listener");
		});

		CountDownLatch cancelGo = new CountDownLatch(1);
		CountDownLatch cancelEntered = new CountDownLatch(1);
		CountDownLatch cancelDone = new CountDownLatch(1);
		AtomicReference<Thread> cancellerRef = new AtomicReference<>();
		AtomicReference<Throwable> cancelFailure = new AtomicReference<>();
		AtomicBoolean fixedHeldMonitorAtPause = new AtomicBoolean(false);
		AtomicReference<Thread.State> cancelStateAtPause = new AtomicReference<>();
		AtomicBoolean cancelReturnedBeforeDelta = new AtomicBoolean(false);
		AtomicReference<Object> localFlagAtPause = new AtomicReference<>();
		AtomicBoolean listenerFiredAtPause = new AtomicBoolean(false);
		AtomicBoolean pauseConsumed = new AtomicBoolean(false);

		SseChatEmitter realOut = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(realOut);
		SseChatEmitter out = spy(realOut);
		doAnswer(invocation -> {
			if (pauseConsumed.compareAndSet(false, true)) {
				order.add("fixed:after-check-before-delta");
				fixedHeldMonitorAtPause.set(Thread.holdsLock(monitor));
				cancelGo.countDown();
				assertThat(cancelEntered.await(5, TimeUnit.SECONDS)).as("取消线程已进入 registry.cancel").isTrue();
				Thread.State state = awaitBlockedOrFinished(cancellerRef.get());
				cancelStateAtPause.set(state);
				cancelReturnedBeforeDelta.set(state == Thread.State.TERMINATED);
				localFlagAtPause.set(this.cancellations.status(RUN_ID).get("localFlag"));
				listenerFiredAtPause.set(cancelListenerFired.get());
				order.add("fixed:check-returned-unmodified");
			}
			return invocation.callRealMethod();
		}).when(out).isTextStarted();
		doAnswer(invocation -> {
			order.add("fixed:delta:" + invocation.getArgument(0));
			return invocation.callRealMethod();
		}).when(out).delta(anyString());

		Thread canceller = new Thread(() -> {
			try {
				cancelGo.await(5, TimeUnit.SECONDS);
				cancelEntered.countDown();
				this.cancellations.cancel(RUN_ID, "inst-test");
				order.add("cancel:returned");
			} catch (Throwable ex) {
				cancelFailure.set(ex);
			} finally {
				cancelDone.countDown();
			}
		}, "fixed-launch-cancel-interleave");
		canceller.setDaemon(true);
		cancellerRef.set(canceller);
		canceller.start();

		List<Message> history = List.of(new SystemMessage("SYSTEM"), new UserMessage("请启动"));
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.of("export", "EXPORT", "EXPORT", 7L, null),
				history, out, FIXED_REPLY);

		assertThat(cancelDone.await(5, TimeUnit.SECONDS)).as("固定收尾释放 monitor 后取消线程必须收尾").isTrue();
		canceller.join(5000);
		assertThat(cancelFailure.get()).as("取消线程不得抛异常").isNull();
		assertThat(canceller.isAlive()).as("取消线程必须结束").isFalse();

		List<Map<String, Object>> liveFrames = FrameWire.normalize(wire.frames());
		List<Map<String, Object>> bodyDeltas = liveFrames.stream()
			.filter(frame -> "delta".equals(frame.get("type")) && !"reasoning".equals(frame.get("kind")))
			.toList();
		List<Map<String, Object>> doneFrames = liveFrames.stream()
			.filter(frame -> "done".equals(frame.get("type")))
			.toList();
		List<Map<String, Object>> archived = this.store.events(RUN_ID);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		List<Message> snapshotHistory = this.codec.deserializeAll(snapshot.getMessageJson());
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Message>> memory = ArgumentCaptor.forClass(List.class);
		verify(this.chatMemory).add(eq(SESSION_ID), memory.capture());
		List<Message> memoryMessages = memory.getValue();

		assertSoftly(softly -> {
			softly.assertThat(fixedHeldMonitorAtPause.get())
				.as("固定收尾线程在暂停点必须已持有 finalizeMonitor")
				.isTrue();
			softly.assertThat(cancelStateAtPause.get())
				.as("固定收尾持锁期间，取消线程必须阻塞在同一 finalizeMonitor 上（旧实现会直接完成置位）")
				.isEqualTo(Thread.State.BLOCKED);
			softly.assertThat(cancelReturnedBeforeDelta.get())
				.as("取消置位不得在固定 delta 之前完成")
				.isFalse();
			softly.assertThat(localFlagAtPause.get())
				.as("固定收尾持锁期间，本地 cancel flag 必须保持未置位")
				.isEqualTo(false);
			softly.assertThat(listenerFiredAtPause.get())
				.as("固定收尾持锁期间，取消监听者不得提前通知")
				.isFalse();
			softly.assertThat(order.indexOf("fixed:delta:" + FIXED_REPLY))
				.as("事件顺序：固定 delta 必须早于取消线程返回，实际顺序=" + order)
				.isGreaterThanOrEqualTo(0)
				.isLessThan(order.indexOf("cancel:returned"));
			softly.assertThat(snapshot.getStatus()).as("固定收尾先持锁 ⇒ 成功先到（DONE），不得形成 CANCELLED 伪组合")
				.isEqualTo(RunSnapshot.DONE);
			softly.assertThat(snapshot.isCancelled()).as("成功先到不得带取消位").isFalse();
			softly.assertThat(snapshot.getFinalText()).isEqualTo(FIXED_REPLY);
			softly.assertThat(bodyDeltas).as("固定正文 delta 恰一次").hasSize(1)
				.first().satisfies(frame -> assertThat(frame).containsEntry("text", FIXED_REPLY));
			softly.assertThat(doneFrames).as("done 恰一条且为成功终态（无 cancelled done）").hasSize(1);
			softly.assertThat(doneFrames).allSatisfy(frame -> assertThat(frame).containsEntry("cancelled", false));
			softly.assertThat(archived.stream()
					.filter(frame -> "error".equals(frame.get("type")))
					.toList())
				.as("不得出现 error 帧")
				.isEmpty();
			softly.assertThat(doneFrames.stream().filter(frame -> Boolean.TRUE.equals(frame.get("cancelled"))).count())
				.as("不得出现取消 done")
				.isZero();
			softly.assertThat(snapshotHistory.stream()
					.filter(AssistantMessage.class::isInstance)
					.map(Message::getText)
					.filter(FIXED_REPLY::equals)
					.count())
				.as("快照 messageJson 的 assistant 恰含一次固定正文")
				.isEqualTo(1);
			softly.assertThat(snapshotHistory.stream()
					.map(Message::getText)
					.filter(Objects::nonNull)
					.mapToInt(text -> occurrenceCount(text, FIXED_REPLY))
					.sum())
				.as("快照消息中固定正文恰好一次")
				.isEqualTo(1);
			softly.assertThat(memoryMessages.stream()
					.filter(AssistantMessage.class::isInstance)
					.map(Message::getText)
					.filter(FIXED_REPLY::equals)
					.count())
				.as("长期记忆 assistant 恰含一次固定正文")
				.isEqualTo(1);
			softly.assertThat(memoryMessages.stream()
					.map(Message::getText)
					.filter(Objects::nonNull)
					.mapToInt(text -> occurrenceCount(text, FIXED_REPLY))
					.sum())
				.as("长期记忆正文中固定正文恰好一次")
				.isEqualTo(1);
		});
	}

	// ── registry 级：本地置位/通知与 cancelState 回填都走同一 monitor ─────────────────

	@Test
	void cancelThreadCannotSetLocalFlagOrNotifyWhileRunMonitorIsHeld() throws Exception {
		this.cancellations.register(RUN_ID);
		Object monitor = this.finalizer.finalizeMonitor(RUN_ID);
		AtomicInteger listenerCalls = new AtomicInteger();
		AtomicBoolean listenerHeldMonitor = new AtomicBoolean(false);
		AtomicReference<Boolean> redisWriteHeldMonitor = new AtomicReference<>();
		doAnswer(invocation -> {
			redisWriteHeldMonitor.set(Thread.holdsLock(monitor));
			return null;
		}).when(this.redisValues).set(anyString(), anyString(), any(Duration.class));
		this.cancellations.onCancel(RUN_ID, () -> {
			listenerCalls.incrementAndGet();
			listenerHeldMonitor.set(Thread.holdsLock(monitor));
		});
		CountDownLatch cancelGo = new CountDownLatch(1);
		CountDownLatch cancelEntered = new CountDownLatch(1);
		CountDownLatch cancelDone = new CountDownLatch(1);
		AtomicReference<CancellationRegistry.CancelResult> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicReference<Thread> cancellerRef = new AtomicReference<>();
		Thread canceller = new Thread(() -> {
			try {
				cancelGo.await(5, TimeUnit.SECONDS);
				cancelEntered.countDown();
				result.set(this.cancellations.cancel(RUN_ID, "inst-test"));
			} catch (Throwable ex) {
				failure.set(ex);
			} finally {
				cancelDone.countDown();
			}
		}, "registry-cancel-monitor-hold");
		canceller.setDaemon(true);
		cancellerRef.set(canceller);
		canceller.start();

		Thread.State stateDuringHold;
		Object flagDuringHold;
		int listenerCallsDuringHold;
		synchronized (monitor) {
			cancelGo.countDown();
			assertThat(cancelEntered.await(5, TimeUnit.SECONDS)).as("取消线程已进入 registry.cancel").isTrue();
			stateDuringHold = awaitBlockedOrFinished(cancellerRef.get());
			flagDuringHold = this.cancellations.status(RUN_ID).get("localFlag");
			listenerCallsDuringHold = listenerCalls.get();
		}

		assertThat(cancelDone.await(5, TimeUnit.SECONDS)).as("释放 monitor 后取消线程必须收尾").isTrue();
		canceller.join(5000);
		assertThat(failure.get()).as("取消线程不得抛异常").isNull();

		Thread.State stateAfterRelease = stateDuringHold;
		Object flagAfterRelease = this.cancellations.status(RUN_ID).get("localFlag");
		assertSoftly(softly -> {
			softly.assertThat(stateAfterRelease)
				.as("固定侧持有 monitor 时，取消线程必须阻塞在 finalizeMonitor 上（不得置位）")
				.isEqualTo(Thread.State.BLOCKED);
			softly.assertThat(flagDuringHold).as("持锁期间本地 cancel flag 不得置位").isEqualTo(false);
			softly.assertThat(listenerCallsDuringHold).as("持锁期间取消监听者不得被通知").isZero();
			softly.assertThat(result.get()).as("取消线程最终完成").isNotNull();
			softly.assertThat(result.get().wokeInProcess()).as("释放后才置位并唤醒").isTrue();
			softly.assertThat(result.get().redisWritten()).as("Redis 权威写仍执行").isTrue();
			softly.assertThat(flagAfterRelease).as("释放后本地 cancel flag 置位").isEqualTo(true);
			softly.assertThat(listenerCalls.get()).as("释放后监听者恰通知一次").isEqualTo(1);
			softly.assertThat(listenerHeldMonitor.get()).as("监听者通知与置位同处 monitor 临界区").isTrue();
			softly.assertThat(redisWriteHeldMonitor.get()).as("Redis 权威写必须在 monitor 之外（不把 Redis I/O 放进锁）")
				.isEqualTo(false);
		});
	}

	@Test
	void cancelStateRedisBackfillAlsoWaitsForRunMonitor() throws Exception {
		this.cancellations.register(RUN_ID);
		when(this.redisValues.get(anyString())).thenReturn("other-instance");
		Object monitor = this.finalizer.finalizeMonitor(RUN_ID);
		AtomicInteger listenerCalls = new AtomicInteger();
		AtomicBoolean listenerHeldMonitor = new AtomicBoolean(false);
		this.cancellations.onCancel(RUN_ID, () -> {
			listenerCalls.incrementAndGet();
			listenerHeldMonitor.set(Thread.holdsLock(monitor));
		});
		CountDownLatch go = new CountDownLatch(1);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<CancellationRegistry.CancelState> stateResult = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicReference<Thread> readerRef = new AtomicReference<>();
		Thread reader = new Thread(() -> {
			try {
				go.await(5, TimeUnit.SECONDS);
				entered.countDown();
				stateResult.set(this.cancellations.cancelState(RUN_ID));
			} catch (Throwable ex) {
				failure.set(ex);
			} finally {
				done.countDown();
			}
		}, "registry-cancel-state-backfill");
		reader.setDaemon(true);
		readerRef.set(reader);
		reader.start();

		Thread.State stateDuringHold;
		Object flagDuringHold;
		int listenerCallsDuringHold;
		synchronized (monitor) {
			go.countDown();
			assertThat(entered.await(5, TimeUnit.SECONDS)).as("读取线程已进入 cancelState").isTrue();
			stateDuringHold = awaitBlockedOrFinished(readerRef.get());
			flagDuringHold = this.cancellations.status(RUN_ID).get("localFlag");
			listenerCallsDuringHold = listenerCalls.get();
		}

		assertThat(done.await(5, TimeUnit.SECONDS)).as("释放 monitor 后 cancelState 线程必须收尾").isTrue();
		reader.join(5000);
		assertThat(failure.get()).as("读取线程不得抛异常").isNull();

		Object flagAfterRelease = this.cancellations.status(RUN_ID).get("localFlag");
		assertSoftly(softly -> {
			softly.assertThat(stateDuringHold)
				.as("cancelState 的 Redis 回填同样必须阻塞在同一 finalizeMonitor 上")
				.isEqualTo(Thread.State.BLOCKED);
			softly.assertThat(flagDuringHold).as("持锁期间回填不得置位").isEqualTo(false);
			softly.assertThat(listenerCallsDuringHold).as("持锁期间回填不得提前通知监听者").isZero();
			softly.assertThat(stateResult.get()).isEqualTo(CancellationRegistry.CancelState.CANCELLED);
			softly.assertThat(flagAfterRelease).as("释放后回填置位").isEqualTo(true);
			softly.assertThat(listenerCalls.get()).as("释放后监听者恰通知一次").isEqualTo(1);
			softly.assertThat(listenerHeldMonitor.get()).as("回填通知同样处于 monitor 临界区").isTrue();
		});
	}

	@Test
	void listenerExceptionDoesNotPreventFlagOrOtherListeners() {
		this.cancellations.register(RUN_ID);
		AtomicInteger goodCalls = new AtomicInteger();
		this.cancellations.onCancel(RUN_ID, () -> {
			throw new IllegalStateException("listener boom");
		});
		this.cancellations.onCancel(RUN_ID, goodCalls::incrementAndGet);

		CancellationRegistry.CancelResult result = this.cancellations.cancel(RUN_ID, "inst-test");

		assertThat(result.wokeInProcess()).isTrue();
		assertThat(result.redisWritten()).isTrue();
		assertThat(goodCalls.get()).as("单个监听者异常不得影响其他监听者（既有语义不变）").isEqualTo(1);
		assertThat(this.cancellations.status(RUN_ID).get("localFlag")).isEqualTo(true);
	}

	// ── 辅助 ──────────────────────────────────────────────────────────────────────

	/**
	 * 给取消注册表注入 per-run 监视器：{@code CancellationRegistry} 复用
	 * {@link CancelledRunFinalizer#finalizeMonitor(String)}，与固定收尾共用同一临界区。
	 */
	private static void wireCancellationRegistryMonitor(CancellationRegistry registry,
	                                                    CancelledRunFinalizer finalizer) {
		registry.setCancelFinalizer(finalizer);
	}

	/**
	 * 等目标线程进入 {@code BLOCKED}（阻塞在 finalizeMonitor 的 monitorenter 上）或已 {@code TERMINATED}
	 * （旧实现未取锁直接完成）。两者都是确定状态：前者 = 新实现被同一 monitor 阻塞；后者 = 旧实现越过临界区。
	 */
	private static Thread.State awaitBlockedOrFinished(Thread thread) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			Thread.State state = thread.getState();
			if (state == Thread.State.BLOCKED || state == Thread.State.TERMINATED) {
				return state;
			}
			try {
				Thread.sleep(2);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new AssertionError("等待线程状态时被中断", ex);
			}
		}
		throw new AssertionError("线程 5s 内既未阻塞在 finalizeMonitor 上也未结束，state=" + thread.getState());
	}

	private static int occurrenceCount(String text, String needle) {
		int count = 0;
		for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
			count++;
		}
		return count;
	}

}
