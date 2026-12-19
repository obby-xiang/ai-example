package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 摘要旁路请求的完整上下文传播：摘要在独立的有界线程池上执行，池线程没有请求身份/语言；
 * 池线程必须按提交时的完整快照重建作用域，并在正常、异常、超时取消后恢复池线程原有上下文。
 */
class ContextSummaryClientIdentityTest {

	private static final int WORKER_COUNT = 4;

	private static final TenantUser PRELOADED_IDENTITY = new TenantUser(700L, 70L);

	@Test
	void summaryModelCallRunsWithTheSubmittingTurnIdentityAndLanguage() throws Exception {
		AtomicReference<TenantUser> observedIdentity = new AtomicReference<>();
		AtomicReference<String> observedLanguage = new AtomicReference<>();
		ContextSummaryClient client = new ContextSummaryClient(new AiProperties(),
				(systemPrompt, userPrompt, runtime) -> {
					observedIdentity.set(RequestContextUtils.currentOrNull());
					observedLanguage.set(RequestContextUtils.currentLocale());
					return ContextSummaryClient.SUMMARY_OPEN + "摘要" + ContextSummaryClient.SUMMARY_CLOSE;
				});

		String summary;
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(new TenantUser(9001L, 7L), RequestContext.EN)) {
			summary = client.summarize("sys", "user", null);
		}
		finally {
			client.close();
		}

		assertThat(summary).isEqualTo("摘要");
		assertThat(observedIdentity.get()).as("摘要池线程必须带提交时的本轮身份")
			.isEqualTo(new TenantUser(9001L, 7L));
		assertThat(observedLanguage.get()).as("摘要池线程必须带提交时的本轮语言")
			.isEqualTo(RequestContext.EN);
		assertThat(RequestContextUtils.currentOrNull()).as("调用线程作用域关闭后不得残留身份").isNull();
	}

	@Test
	void summaryCallableRestoresPreloadedPoolContextAfterSuccess() throws Exception {
		AtomicReference<TenantUser> observedIdentity = new AtomicReference<>();
		AtomicReference<String> observedLanguage = new AtomicReference<>();
		ContextSummaryClient client = new ContextSummaryClient(new AiProperties(),
				(systemPrompt, userPrompt, runtime) -> {
					observedIdentity.set(RequestContextUtils.currentOrNull());
					observedLanguage.set(RequestContextUtils.currentLocale());
					return ContextSummaryClient.SUMMARY_OPEN + "摘要" + ContextSummaryClient.SUMMARY_CLOSE;
				});
		ExecutorService pool = client.executor();
		Map<Thread, RequestContextUtils.SafeCloseable> preloaded =
				preloadAllWorkers(pool, PRELOADED_IDENTITY, RequestContext.ZH);
		try {
			String summary;
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9001L, 7L), RequestContext.EN)) {
				summary = client.summarize("sys", "user", null);
			}
			assertThat(summary).isEqualTo("摘要");
			assertThat(observedIdentity.get()).isEqualTo(new TenantUser(9001L, 7L));
			assertThat(observedLanguage.get()).isEqualTo(RequestContext.EN);
			assertThat(observeAllWorkers(pool)).allSatisfy(observation -> {
				assertThat(observation.identity()).isEqualTo(PRELOADED_IDENTITY);
				assertThat(observation.language()).isEqualTo(RequestContext.ZH);
			});
		}
		finally {
			closeAllWorkers(pool, preloaded);
			client.close();
		}
	}

	@Test
	void summaryCallableRestoresPreloadedPoolContextAfterException() throws Exception {
		ContextSummaryClient client = new ContextSummaryClient(new AiProperties(),
				(systemPrompt, userPrompt, runtime) -> {
					throw new IllegalStateException("summary boom");
				});
		ExecutorService pool = client.executor();
		Map<Thread, RequestContextUtils.SafeCloseable> preloaded =
				preloadAllWorkers(pool, PRELOADED_IDENTITY, RequestContext.ZH);
		try {
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9002L, 8L), RequestContext.EN)) {
				Throwable thrown = catchThrowable(() -> client.summarize("sys", "user", null));
				assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("summary boom");
			}
			assertThat(observeAllWorkers(pool)).allSatisfy(observation -> {
				assertThat(observation.identity()).isEqualTo(PRELOADED_IDENTITY);
				assertThat(observation.language()).isEqualTo(RequestContext.ZH);
			});
		}
		finally {
			closeAllWorkers(pool, preloaded);
			client.close();
		}
	}

	@Test
	void summaryCallableRestoresPreloadedPoolContextAfterTimeoutAndKeepsErrorCode() throws Exception {
		AiProperties properties = new AiProperties();
		properties.getContext().setSummaryTimeout(Duration.ofMillis(120L));
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		ContextSummaryClient client = new ContextSummaryClient(properties,
				(systemPrompt, userPrompt, runtime) -> {
					started.countDown();
					try {
						Thread.sleep(5_000L);
					}
					catch (InterruptedException ex) {
						interrupted.countDown();
						throw ex;
					}
					return ContextSummaryClient.SUMMARY_OPEN + "迟到摘要" + ContextSummaryClient.SUMMARY_CLOSE;
				});
		ExecutorService pool = client.executor();
		Map<Thread, RequestContextUtils.SafeCloseable> preloaded =
				preloadAllWorkers(pool, PRELOADED_IDENTITY, RequestContext.ZH);
		try {
			Throwable thrown;
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9003L, 9L), RequestContext.EN)) {
				thrown = catchThrowable(() -> client.summarize("sys", "user", null));
			}
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("超时必须中断池线程上的摘要调用").isTrue();
			assertThat(thrown).isInstanceOf(CodedIllegalStateException.class)
				.satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
					.isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));
			assertThat(thrown.getMessage()).contains("summary request timed out");
			assertThat(observeAllWorkers(pool)).allSatisfy(observation -> {
				assertThat(observation.identity()).isEqualTo(PRELOADED_IDENTITY);
				assertThat(observation.language()).isEqualTo(RequestContext.ZH);
			});
		}
		finally {
			closeAllWorkers(pool, preloaded);
			client.close();
		}
	}

	private static Map<Thread, RequestContextUtils.SafeCloseable> preloadAllWorkers(ExecutorService pool,
			TenantUser identity, String language) throws Exception {
		Map<Thread, RequestContextUtils.SafeCloseable> scopes = new ConcurrentHashMap<>();
		CountDownLatch started = new CountDownLatch(WORKER_COUNT);
		CountDownLatch gate = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(WORKER_COUNT);
		for (int i = 0; i < WORKER_COUNT; i++) {
			pool.execute(() -> {
				RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(identity, language);
				scopes.put(Thread.currentThread(), scope);
				started.countDown();
				try {
					gate.await(5, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					finished.countDown();
				}
			});
		}
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		gate.countDown();
		assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(scopes).hasSize(WORKER_COUNT);
		return scopes;
	}

	private static List<Observation> observeAllWorkers(ExecutorService pool) throws Exception {
		List<Observation> out = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch started = new CountDownLatch(WORKER_COUNT);
		CountDownLatch gate = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(WORKER_COUNT);
		for (int i = 0; i < WORKER_COUNT; i++) {
			pool.execute(() -> {
				out.add(new Observation(RequestContextUtils.currentOrNull(), RequestContextUtils.currentLocale()));
				started.countDown();
				try {
					gate.await(5, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					finished.countDown();
				}
			});
		}
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		gate.countDown();
		assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
		return new ArrayList<>(out);
	}

	private static void closeAllWorkers(ExecutorService pool, Map<Thread, RequestContextUtils.SafeCloseable> scopes)
			throws Exception {
		CountDownLatch started = new CountDownLatch(WORKER_COUNT);
		CountDownLatch gate = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(WORKER_COUNT);
		for (int i = 0; i < WORKER_COUNT; i++) {
			pool.execute(() -> {
				RequestContextUtils.SafeCloseable scope = scopes.remove(Thread.currentThread());
				if (scope != null) {
					scope.close();
				}
				started.countDown();
				try {
					gate.await(5, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					finished.countDown();
				}
			});
		}
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		gate.countDown();
		assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(scopes).isEmpty();
	}

	private record Observation(TenantUser identity, String language) {
	}

}
