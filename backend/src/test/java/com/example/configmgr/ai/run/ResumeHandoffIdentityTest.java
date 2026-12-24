package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑交棒的身份恢复（租户任务3）：续跑入口必须有调用身份，交棒执行体可能在无身份的池线程运行。
 *
 * <p>被钉住的形态：入口在显式调用身份下执行；交棒给挂起池的驱动任务运行在<b>无身份</b>的线程上，
 * 必须在<b>快照身份</b>下运行 {@code driveResumed}。用例断言驱动回调看到的身份，并确认调用线程返回后不残留身份。
 */
class ResumeHandoffIdentityTest {

	private static final String RUN_ID = "run-resume-identity";

	private static final String SESSION_ID = "s-resume-identity";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final AtomicReference<TenantUser> observed = new AtomicReference<>();

	private final AtomicReference<String> observedLanguage = new AtomicReference<>();

	@Test
	void handoffDrivesResumedTurnWithSnapshotIdentityWhenExecutorThreadHasNone() throws Exception {
		seedSuspendedRun();
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		CountDownLatch driveDone = new CountDownLatch(1);
		doAnswer(invocation -> {
			Runnable task = invocation.getArgument(0, Runnable.class);
			CompletableFuture.runAsync(task).whenComplete((ignored, error) -> driveDone.countDown());
			return null;
		}).when(this.executor).execute(any(Runnable.class));
		doAnswer(invocation -> {
			this.observed.set(RequestContextUtils.currentOrNull());
			this.observedLanguage.set(RequestContextUtils.currentLocale());
			return null;
		}).when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");

		ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
				this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);

		ResumeService.ResumeResult result;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			result = service.resume(RUN_ID);
		}

		assertThat(driveDone.await(5, TimeUnit.SECONDS)).as("交棒执行体应完成驱动").isTrue();
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(this.observed.get()).as("驱动任务必须在快照身份下续跑")
			.isEqualTo(new TenantUser(9001L, 7L));
		assertThat(this.observedLanguage.get()).as("英文快照续跑必须保持快照语言 EN")
			.isEqualTo(RequestContext.EN);
		assertThat(RequestContextUtils.currentOrNull()).as("续跑入口返回后不得在调用线程残留身份").isNull();
	}

	@Test
	void driveResumedTaskOpensSnapshotFullContextWithoutOuterWrapper() throws Exception {
		RunSnapshot snapshot = seedSuspendedRun();
		when(this.cancellations.cancelState(anyString()))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
				this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);
		Class<?> stateClass = Class.forName("com.example.configmgr.ai.run.ResumeService$ResumeState");
		Constructor<?> constructor = stateClass.getDeclaredConstructor(ResumeService.class, String.class, String.class,
				LeaseService.Lease.class, boolean.class, String.class);
		constructor.setAccessible(true);
		Object resumeState = constructor.newInstance(service, RUN_ID, "resume-direct-" + RUN_ID, null, false, "TEST");
		ReflectionTestUtils.setField(resumeState, "snapshot", snapshot);
		ReflectionTestUtils.setField(resumeState, "sessionId", SESSION_ID);
		Method driveTask = ResumeService.class.getDeclaredMethod("driveResumedTask", stateClass, AiContext.class,
				List.class, SseChatEmitter.class);
		driveTask.setAccessible(true);
		AtomicReference<TenantUser> identity = new AtomicReference<>();
		AtomicReference<String> language = new AtomicReference<>();
		doAnswer(invocation -> {
			identity.set(RequestContextUtils.currentOrNull());
			language.set(RequestContextUtils.currentLocale());
			return null;
		}).when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));

		CompletableFuture.runAsync(() -> {
			try {
				driveTask.invoke(service, resumeState, AiContext.empty(), List.of(new UserMessage("继续")), this.emitter);
			} catch (ReflectiveOperationException ex) {
				throw new IllegalStateException(ex);
			}
		}).get(5, TimeUnit.SECONDS);

		assertThat(identity.get()).as("driveResumed 必须自行恢复快照身份，不依赖外层包装")
			.isEqualTo(new TenantUser(9001L, 7L));
		assertThat(language.get()).as("driveResumed 必须自行使用快照语言 EN，不回落调用线程或默认 ZH")
			.isEqualTo(RequestContext.EN);
	}

	@Test
	void driveResumedTaskExceptionWithoutOuterWrapperUsesSnapshotFullContextForFailureAndCleanup() throws Exception {
		AtomicReference<TenantUser> storeReadIdentity = new AtomicReference<>();
		AtomicReference<String> storeReadLanguage = new AtomicReference<>();
		AtomicReference<TenantUser> storeWriteIdentity = new AtomicReference<>();
		AtomicReference<String> storeWriteLanguage = new AtomicReference<>();
		InMemoryRunStore observingStore = new InMemoryRunStore() {
			@Override
			public RunSnapshot get(String runId) {
				storeReadIdentity.set(RequestContextUtils.currentOrNull());
				storeReadLanguage.set(RequestContextUtils.currentLocale());
				return super.get(runId);
			}

			@Override
			public boolean isTerminalSavedUnlessCancelled(RunSnapshot snapshot) {
				storeWriteIdentity.set(RequestContextUtils.currentOrNull());
				storeWriteLanguage.set(RequestContextUtils.currentLocale());
				return super.isTerminalSavedUnlessCancelled(snapshot);
			}
		};
		RunSnapshot snapshot = seedSuspendedRun(observingStore);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		AtomicReference<TenantUser> historyIdentity = new AtomicReference<>();
		AtomicReference<String> historyLanguage = new AtomicReference<>();
		when(this.chatService.failureHistory(any(RunSnapshot.class), any(), any(), any(), any()))
			.thenAnswer(invocation -> {
				historyIdentity.set(RequestContextUtils.currentOrNull());
				historyLanguage.set(RequestContextUtils.currentLocale());
				return null;
			});
		doThrow(new IllegalStateException("drive failure")).when(this.chatService)
			.driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
		ResumeService service = new ResumeService(observingStore, this.registry, this.codec, this.chatService,
				this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);
		Object resumeState = resumeState(service, snapshot);
		Method driveTask = driveResumedTaskMethod(resumeState);

		CompletableFuture.runAsync(() -> {
			try {
				driveTask.invoke(service, resumeState, AiContext.empty(), List.of(new UserMessage("继续")), this.emitter);
			} catch (ReflectiveOperationException ex) {
				throw new IllegalStateException(ex);
			}
		}).get(5, TimeUnit.SECONDS);

		assertThat(snapshot.getStatus()).as("异常出口必须落 FAILED 终态").isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).as("英文快照异常出口使用英文失败文案")
			.isEqualTo(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED + "："
					+ ResumeService.AI_RESUME_FAILED_MESSAGE_EN);
		verify(this.emitter).error(eq(com.example.configmgr.common.ErrorCodes.AI_RESUME_FAILED),
				eq(ResumeService.AI_RESUME_FAILED_MESSAGE_EN));
		assertThat(storeReadIdentity.get()).isEqualTo(new TenantUser(9001L, 7L));
		assertThat(storeReadLanguage.get()).isEqualTo(RequestContext.EN);
		assertThat(storeWriteIdentity.get()).isEqualTo(new TenantUser(9001L, 7L));
		assertThat(storeWriteLanguage.get()).isEqualTo(RequestContext.EN);
		assertThat(historyIdentity.get()).isEqualTo(new TenantUser(9001L, 7L));
		assertThat(historyLanguage.get()).isEqualTo(RequestContext.EN);
	}

	private RunSnapshot seedSuspendedRun() {
		return seedSuspendedRun(this.store);
	}

	private RunSnapshot seedSuspendedRun(InMemoryRunStore target) {
		RunSnapshot snapshot;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(9001L, 7L)) {
			snapshot = target.seedRun(RUN_ID, SESSION_ID);
			snapshot.setTenantId(9001L);
			snapshot.setUserId(7L);
			snapshot.setLanguage(RequestContext.EN);
			snapshot.setModelId("deepseek-flash");
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			snapshot.setContext(AiContext.empty().toMap());
			List<Message> history = new ArrayList<>();
			history.add(new SystemMessage("PERSONA"));
			history.add(new UserMessage("继续"));
			snapshot.setMessageJson(this.codec.serializeAll(history));
			target.save(snapshot);
		}
		return snapshot;
	}

	private static Object resumeState(ResumeService service, RunSnapshot snapshot) throws Exception {
		Class<?> stateClass = Class.forName("com.example.configmgr.ai.run.ResumeService$ResumeState");
		Constructor<?> constructor = stateClass.getDeclaredConstructor(ResumeService.class, String.class, String.class,
				LeaseService.Lease.class, boolean.class, String.class);
		constructor.setAccessible(true);
		Object resumeState = constructor.newInstance(service, RUN_ID, "resume-direct-" + RUN_ID, null, false, "TEST");
		ReflectionTestUtils.setField(resumeState, "snapshot", snapshot);
		ReflectionTestUtils.setField(resumeState, "sessionId", SESSION_ID);
		return resumeState;
	}

	private static Method driveResumedTaskMethod(Object resumeState) throws Exception {
		Method driveTask = ResumeService.class.getDeclaredMethod("driveResumedTask", resumeState.getClass(),
				AiContext.class, List.class, SseChatEmitter.class);
		driveTask.setAccessible(true);
		return driveTask;
	}

}
