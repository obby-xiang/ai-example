package com.example.configmgr.ai.tenant;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 身份与语言传播基座（{@link RequestContextTaskDecorator}）的直接测试：
 * 提交线程完整快照进入池线程；正常、异常、取消后恢复池线程进入前的完整上下文。
 *
 * <p>
 * 薄基座单点不替代各执行器接入验收。
 */
class RequestContextPropagationTest {

	@Test
	void decoratorCarriesIdentityAndLanguageIntoPoolThreadAndAnonymousTaskHasNone() throws Exception {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(1);
		executor.setThreadNamePrefix("tenant-ctx-");
		executor.setTaskDecorator(new RequestContextTaskDecorator());
		executor.initialize();
		try {
			AtomicReference<TenantUser> identitySeenInPool = new AtomicReference<>();
			AtomicReference<String> languageSeenInPool = new AtomicReference<>();
			CountDownLatch done = new CountDownLatch(1);
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(2L, 202L), RequestContext.EN)) {
				executor.execute(() -> {
					identitySeenInPool.set(RequestContextUtils.currentOrNull());
					languageSeenInPool.set(RequestContextUtils.currentLocale());
					done.countDown();
				});
			}

			assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(identitySeenInPool.get()).isEqualTo(new TenantUser(2L, 202L));
			assertThat(languageSeenInPool.get()).isEqualTo(RequestContext.EN);

			AtomicReference<Throwable> missingIdentity = new AtomicReference<>();
			AtomicReference<String> anonymousLanguage = new AtomicReference<>();
			CountDownLatch second = new CountDownLatch(1);
			executor.execute(() -> {
				try {
					RequestContextUtils.getTenantId();
				}
				catch (Throwable ex) {
					missingIdentity.set(ex);
				}
				anonymousLanguage.set(RequestContextUtils.currentLocale());
				second.countDown();
			});
			assertThat(second.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(missingIdentity.get()).as("提交时没有身份 ⇒ 池线程也不得凭空产生身份")
				.isInstanceOf(IllegalStateException.class);
			assertThat(anonymousLanguage.get()).as("匿名任务语言回落默认 ZH").isEqualTo(RequestContext.ZH);
		}
		finally {
			executor.shutdown();
		}
	}

	@Test
	void decoratorRestoresPreexistingWorkerContextAfterNormalAndExceptionalTasks() throws Exception {
		ExecutorService raw = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "tenant-ctx-worker");
			thread.setDaemon(true);
			return thread;
		});
		try {
			AtomicReference<RequestContextUtils.SafeCloseable> preloaded = new AtomicReference<>();
			runOn(raw, () -> preloaded.set(
					RequestContextUtils.useContext(new TenantUser(700L, 70L), RequestContext.ZH)));
			RequestContextTaskDecorator decorator = new RequestContextTaskDecorator();

			AtomicReference<TenantUser> normalIdentity = new AtomicReference<>();
			AtomicReference<String> normalLanguage = new AtomicReference<>();
			Runnable normalTask = () -> {
				normalIdentity.set(RequestContextUtils.currentOrNull());
				normalLanguage.set(RequestContextUtils.currentLocale());
			};
			Runnable decoratedNormal;
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9001L, 7L), RequestContext.EN)) {
				decoratedNormal = decorator.decorate(normalTask);
			}
			runOn(raw, decoratedNormal);

			assertThat(normalIdentity.get()).isEqualTo(new TenantUser(9001L, 7L));
			assertThat(normalLanguage.get()).isEqualTo(RequestContext.EN);
			assertThat(captureOn(raw)).as("正常任务后必须恢复池线程原有完整上下文（不是清空）")
				.isEqualTo(new Observation(new TenantUser(700L, 70L), RequestContext.ZH));

			Runnable failingTask = () -> {
				throw new IllegalStateException("decorated task boom");
			};
			Runnable decoratedFailing;
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9002L, 8L), RequestContext.EN)) {
				decoratedFailing = decorator.decorate(failingTask);
			}
			Throwable failure = catchThrowable(() -> runOn(raw, decoratedFailing));
			assertThat(failure).isNotNull();
			Throwable cause = failure instanceof ExecutionException && failure.getCause() != null
					? failure.getCause() : failure;
			assertThat(cause).isInstanceOf(IllegalStateException.class);
			assertThat(captureOn(raw)).as("异常任务后必须恢复池线程原有完整上下文")
				.isEqualTo(new Observation(new TenantUser(700L, 70L), RequestContext.ZH));

			closeOn(raw, preloaded.get());
			assertThat(captureOn(raw)).isEqualTo(new Observation(null, RequestContext.ZH));
		}
		finally {
			raw.shutdownNow();
		}
	}

	@Test
	void decoratorRestoresPreexistingWorkerContextAfterInterruption() throws Exception {
		ExecutorService raw = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "tenant-ctx-interrupt");
			thread.setDaemon(true);
			return thread;
		});
		try {
			AtomicReference<RequestContextUtils.SafeCloseable> preloaded = new AtomicReference<>();
			runOn(raw, () -> preloaded.set(
					RequestContextUtils.useContext(new TenantUser(700L, 70L), RequestContext.ZH)));
			RequestContextTaskDecorator decorator = new RequestContextTaskDecorator();
			CountDownLatch started = new CountDownLatch(1);
			CountDownLatch interrupted = new CountDownLatch(1);
			Runnable blocking = () -> {
				started.countDown();
				try {
					Thread.sleep(10_000L);
				}
				catch (InterruptedException ex) {
					interrupted.countDown();
				}
			};
			Runnable decoratedBlocking;
			try (RequestContextUtils.SafeCloseable ignored =
					RequestContextUtils.useContext(new TenantUser(9003L, 9L), RequestContext.EN)) {
				decoratedBlocking = decorator.decorate(blocking);
			}
			Future<?> future = raw.submit(decoratedBlocking);
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			future.cancel(true);
			assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(captureOn(raw)).as("中断退出后必须恢复池线程原有完整上下文")
				.isEqualTo(new Observation(new TenantUser(700L, 70L), RequestContext.ZH));

			closeOn(raw, preloaded.get());
			assertThat(captureOn(raw)).isEqualTo(new Observation(null, RequestContext.ZH));
		}
		finally {
			raw.shutdownNow();
		}
	}

	private static void runOn(ExecutorService raw, Runnable task) throws Exception {
		raw.submit(task).get(5, TimeUnit.SECONDS);
	}

	private static Observation captureOn(ExecutorService raw) throws Exception {
		return raw.submit(() -> new Observation(RequestContextUtils.currentOrNull(),
				RequestContextUtils.currentLocale())).get(5, TimeUnit.SECONDS);
	}

	private static void closeOn(ExecutorService raw, RequestContextUtils.SafeCloseable scope) throws Exception {
		if (scope != null) {
			runOn(raw, scope::close);
		}
	}

	private record Observation(TenantUser identity, String language) {
	}

}
