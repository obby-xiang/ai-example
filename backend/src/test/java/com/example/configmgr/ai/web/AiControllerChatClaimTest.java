package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d：/chat 首轮 create→claim，finally release。
 */
class AiControllerChatClaimTest {

	private static final String SESSION = "1001";

	private final ConversationFactStore facts = mock(ConversationFactStore.class);

	private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

	private final ResilientChatService service = mock(ResilientChatService.class);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final RunStore runStore = mock(RunStore.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ClaimToken token = new ClaimToken("owner-1", 1L, Instant.now().plusSeconds(60));

	private final com.example.configmgr.ai.run.ClientRequestRegistry clientRequests =
		mock(com.example.configmgr.ai.run.ClientRequestRegistry.class);

	@Test
	void claimClientRequestRejectionCleansUpOnceEvenIfReleaseThrows() {
		AiController controller = controller(directExecutor());
		ReflectionTestUtils.setField(controller, "clientRequests", this.clientRequests);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenThrow(new IllegalStateException("release failed"));
		when(this.clientRequests.claim(anyString(), anyString(), anyString()))
			.thenReturn(new com.example.configmgr.ai.run.ClientRequestRegistry.Claim(
				com.example.configmgr.ai.run.ClientRequestRegistry.ClaimState.ALREADY_BOUND, "other-run"));

		ResponseEntity<?> response = controller.chat(new AiChatRequest(SESSION, "你好", null, null, null, null,
			"client-1", null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		verify(this.claims, times(1)).release(SESSION, this.token);
		verify(this.clientRequests, times(1)).releaseBinding(anyString(), anyString(), anyString());
		verify(this.registry, never()).close(anyString());
	}

	@Test
	void poolRejectionClosesRegistryAndClearsClientRequestEvenIfReleaseThrows() {
		ThreadPoolTaskExecutor rejecting = mock(ThreadPoolTaskExecutor.class);
		doThrow(new RejectedExecutionException("pool saturated")).when(rejecting).execute(any(Runnable.class));
		AiController controller = controller(rejecting);
		ReflectionTestUtils.setField(controller, "clientRequests", this.clientRequests);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenThrow(new IllegalStateException("release failed"));
		when(this.clientRequests.claim(anyString(), anyString(), anyString()))
			.thenReturn(new com.example.configmgr.ai.run.ClientRequestRegistry.Claim(
				com.example.configmgr.ai.run.ClientRequestRegistry.ClaimState.CLAIMED, null));

		ResponseEntity<?> response = controller.chat(new AiChatRequest(SESSION, "你好", null, null, null, null,
			"client-2", null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		verify(this.claims, times(1)).release(SESSION, this.token);
		verify(this.registry, times(1)).close(anyString());
		verify(this.clientRequests, times(1)).releaseBinding(anyString(), anyString(), anyString());
	}

	@Test
	void claimIsHeldUntilAsyncDriveCompletes() {
		ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
		java.util.concurrent.atomic.AtomicReference<Runnable> task = new java.util.concurrent.atomic.AtomicReference<>();
		org.mockito.Mockito.doAnswer(invocation -> {
			task.set(invocation.getArgument(0));
			return null;
		}).when(executor).execute(any(Runnable.class));
		AiController controller = controller(executor);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		ResponseEntity<?> response = controller.chat(request());

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.claims, never()).release(anyString(), any(ClaimToken.class));
		assertThat(task.get()).isNotNull();
		task.get().run();
		verify(this.claims, times(1)).release(SESSION, this.token);
	}

	@Test
	void claimIsReleasedWhenAsyncDriveThrows() {
		ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
		java.util.concurrent.atomic.AtomicReference<Runnable> task = new java.util.concurrent.atomic.AtomicReference<>();
		org.mockito.Mockito.doAnswer(invocation -> {
			task.set(invocation.getArgument(0));
			return null;
		}).when(executor).execute(any(Runnable.class));
		doThrow(new IllegalStateException("drive failed")).when(this.service)
			.chatWithContext(any(com.example.configmgr.ai.run.RunExecutionContext.class), any(), any());
		AiController controller = controller(executor);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		assertThat(controller.chat(request()).getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.claims, never()).release(anyString(), any(ClaimToken.class));
		task.get().run();
		verify(this.claims, times(1)).release(SESSION, this.token);
	}

	@Test
	void secondChatStillBusyBeforeTheDriveFinishes() {
		ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
		java.util.concurrent.atomic.AtomicReference<Runnable> task = new java.util.concurrent.atomic.AtomicReference<>();
		org.mockito.Mockito.doAnswer(invocation -> {
			task.set(invocation.getArgument(0));
			return null;
		}).when(executor).execute(any(Runnable.class));
		AiController controller = controller(executor);
		AtomicBoolean first = new AtomicBoolean(true);
		when(this.claims.tryClaim(any(ClaimRequest.class)))
			.thenAnswer(invocation -> first.getAndSet(false) ? Optional.of(this.token) : Optional.empty());
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		assertThat(controller.chat(request()).getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(controller.chat(request()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		verify(this.claims, never()).release(anyString(), any(ClaimToken.class));

		task.get().run();
		verify(this.claims, times(1)).release(SESSION, this.token);
	}

	@Test
	void firstChatCreatesMetaBeforeClaim() {
		AiController controller = controller(directExecutor());
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		ResponseEntity<?> response = controller.chat(request());

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		InOrder order = inOrder(this.facts, this.claims);
		order.verify(this.facts).create(anyString(), any(Instant.class));
		order.verify(this.claims).tryClaim(any(ClaimRequest.class));
		verify(this.claims).release(SESSION, this.token);

		clearInvocations(this.claims);
		doThrow(FactAccessException.notFound()).when(this.facts).create(anyString(), any(Instant.class));
		ResponseEntity<?> missingOwner = controller.chat(request());
		assertThat(missingOwner.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
		verify(this.claims, never()).tryClaim(any(ClaimRequest.class));
	}

	@Test
	void concurrentFirstChatCreatesOneMetaAndOneClaim() throws Exception {
		AiController controller = controller(directExecutor());
		AtomicBoolean first = new AtomicBoolean(true);
		when(this.claims.tryClaim(any(ClaimRequest.class)))
			.thenAnswer(invocation -> first.getAndSet(false) ? Optional.of(this.token) : Optional.empty());
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		ExecutorService workers = Executors.newFixedThreadPool(2);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger ok = new AtomicInteger();
		AtomicInteger busy = new AtomicInteger();
		try {
			for (int i = 0; i < 2; i++) {
				workers.submit(() -> {
					start.await();
					ResponseEntity<?> response = controller.chat(request());
					if (response.getStatusCode() == HttpStatus.OK) {
						ok.incrementAndGet();
					} else if (response.getStatusCode() == HttpStatus.CONFLICT) {
						busy.incrementAndGet();
					}
					return null;
				});
			}
			start.countDown();
			workers.shutdown();
			assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
		} finally {
			workers.shutdownNow();
		}

		assertThat(ok.get()).as("只有一个首轮拿到 claim").isEqualTo(1);
		assertThat(busy.get()).as("另一个是 409 SESSION_BUSY").isEqualTo(1);
		verify(this.facts, times(2)).create(anyString(), any(Instant.class));
		verify(this.claims, times(2)).tryClaim(any(ClaimRequest.class));
		verify(this.claims, times(1)).release(SESSION, this.token);
	}

	@Test
	void syncSubmitRuntimeExceptionReleasesClaimExactlyOnce() {
		ThreadPoolTaskExecutor failing = mock(ThreadPoolTaskExecutor.class);
		doThrow(new IllegalStateException("submit failed")).when(failing).execute(any(Runnable.class));
		AiController controller = controller(failing);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		assertThatThrownBy(() -> controller.chat(request())).isInstanceOf(IllegalStateException.class);

		verify(this.claims, times(1)).release(SESSION, this.token);
	}

	@Test
	void asyncFinallyStillClosesRegistryWhenReleaseThrows() {
		ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
		java.util.concurrent.atomic.AtomicReference<Runnable> task = new java.util.concurrent.atomic.AtomicReference<>();
		org.mockito.Mockito.doAnswer(invocation -> {
			task.set(invocation.getArgument(0));
			return null;
		}).when(executor).execute(any(Runnable.class));
		AiController controller = controller(executor);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		doThrow(new IllegalStateException("release failed")).when(this.claims)
			.release(anyString(), any(ClaimToken.class));
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
			.getLogger(AiController.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
			new ch.qos.logback.core.read.ListAppender<>();
		appender.start();
		logger.addAppender(appender);

		try {
			assertThat(controller.chat(request()).getStatusCode()).isEqualTo(HttpStatus.OK);
			assertThatCode(task.get()::run).doesNotThrowAnyException();

			verify(this.claims, times(1)).release(SESSION, this.token);
			verify(this.registry, times(1)).close(anyString());
			assertThat(appender.list).anySatisfy(event -> {
				assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
				assertThat(event.getFormattedMessage())
					.contains("conversation claim release failed")
					.contains("sessionId=" + SESSION)
					.contains("runId=");
				assertThat(event.getThrowableProxy()).isNotNull();
				assertThat(event.getThrowableProxy().getMessage()).contains("release failed");
			});
		}
		finally {
			logger.detachAppender(appender);
		}
	}

	@Test
	void chatReleasesClaimOnSubmitRejection() {
		ThreadPoolTaskExecutor rejecting = mock(ThreadPoolTaskExecutor.class);
		doThrow(new RejectedExecutionException("pool saturated")).when(rejecting).execute(any(Runnable.class));
		AiController controller = controller(rejecting);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

		ResponseEntity<?> response = controller.chat(request());

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		verify(this.claims, times(1)).release(SESSION, this.token);
		verify(this.facts, times(1)).create(anyString(), any(Instant.class));
	}

	@Test
	void registryCloseFailureStillClearsClientRequestAndReleasesOnce() {
		ThreadPoolTaskExecutor rejecting = mock(ThreadPoolTaskExecutor.class);
		doThrow(new RejectedExecutionException("pool saturated")).when(rejecting).execute(any(Runnable.class));
		AiController controller = controller(rejecting);
		ReflectionTestUtils.setField(controller, "clientRequests", this.clientRequests);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.token));
		when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		when(this.clientRequests.claim(anyString(), anyString(), anyString()))
			.thenReturn(new com.example.configmgr.ai.run.ClientRequestRegistry.Claim(
				com.example.configmgr.ai.run.ClientRequestRegistry.ClaimState.CLAIMED, null));
		doThrow(new IllegalStateException("close failed")).when(this.registry).close(anyString());

		ResponseEntity<?> response = controller.chat(new AiChatRequest(SESSION, "你好", null, null, null, null,
			"client-3", null, null));

		assertThat(response.getStatusCode()).as("close 抛错不得改写池拒绝响应").isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		verify(this.claims, times(1)).release(SESSION, this.token);
		verify(this.registry, times(1)).close(anyString());
		verify(this.clientRequests, times(1)).releaseBinding(anyString(), anyString(), anyString());
	}

	@Test
	void failureFactsReplaceTurnPassesClaim() {
		AiController controller = controller(directExecutor());
		String runId = "conv-claim.00000000-0000-3000-8000-000000000099";
		String turnId = UUID.randomUUID().toString();
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION);
		snapshot.setTurnId(turnId);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		Instant now = Instant.now();
		when(this.facts.loadTail(SESSION, 1))
			.thenReturn(new ConversationSnapshot(SESSION, 1L, 101L, now, now, now, "ACTIVE", 1, 4L,
				List.of(), null, List.of(), false));
		when(this.runStore.claimFor(runId)).thenReturn(this.token);
		when(this.facts.replaceTurn(eq(SESSION), any(TurnFact.class), eq(this.token))).thenReturn(5L);

		ReflectionTestUtils.invokeMethod(controller, "appendFailureFacts", snapshot, "AI_RUN_FAILED",
			List.of(new UserMessage("失败正文")), this.token);

		verify(this.facts).replaceTurn(eq(SESSION), any(TurnFact.class), eq(this.token));
		verify(this.facts, never()).replaceTurn(eq(SESSION), any(TurnFact.class));
	}

	private AiController controller(ThreadPoolTaskExecutor executor) {
		AiAvailability availability = mock(AiAvailability.class);
		when(availability.isAvailable()).thenReturn(true);
		when(availability.code()).thenReturn("AI_AVAILABLE");
		RedisAvailability redis = mock(RedisAvailability.class);
		when(redis.isAvailable()).thenReturn(true);
		when(this.registry.of(anyString())).thenReturn(this.emitter);
		AiController controller = new AiController(availability, provider(this.service),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class),
				mock(ConfirmGate.class), this.runStore, this.registry, mock(CancellationRegistry.class), redis,
				executor, new AiProperties(), mock(Environment.class), mock(JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "conversationFactStore", this.facts);
		ReflectionTestUtils.setField(controller, "claimCoordinator", this.claims);
		ReflectionTestUtils.setField(controller, "inputSanitizer", new com.example.configmgr.ai.gate.InputSanitizer());
		return controller;
	}

	private static AiChatRequest request() {
		return new AiChatRequest(SESSION, "你好", null, null, null, null, null, null, null);
	}

	private static ThreadPoolTaskExecutor directExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
			@Override
			public void execute(Runnable task) {
				task.run();
			}
		};
		executor.initialize();
		return executor;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

}
