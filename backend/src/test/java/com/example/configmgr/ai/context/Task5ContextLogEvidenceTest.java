package com.example.configmgr.ai.context;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class Task5ContextLogEvidenceTest {

	private final AiProperties properties = new AiProperties();

	@Test
	void contextStateStillFallsBackOnDirtyValuesAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ContextState.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("used", "bad-value");
			raw.put("turns", " 7 ");
			raw.put("providerId", "oops-id");

			ContextState state = ContextState.fromFields(raw);

			assertThat(state.usedTokens()).as("脏值仍回落 fallback").isZero();
			assertThat(state.compactedTurns()).as("正常值解析不变").isEqualTo(7);
			assertThat(state.providerId()).as("非法 providerId 仍为 null").isNull();
			List<ILoggingEvent> warns = appender.list.stream()
				.filter(event -> event.getLevel() == Level.WARN)
				.collect(Collectors.toList());
			assertThat(warns).hasSize(2);
			assertThat(warns).allSatisfy(event -> {
				assertThat(event.getThrowableProxy()).isNotNull();
				assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NumberFormatException.class.getName());
				assertThat(event.getFormattedMessage()).doesNotContain("bad-value").doesNotContain("oops-id");
			});
			assertThat(warns).anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("key=used"));
			assertThat(warns).anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("key=providerId"));
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void toolResultShrinkStillSkipsMalformedEnvelopeAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ToolResultShrink.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			List<Message> history = List.of(
				new UserMessage("旧问题"),
				AssistantMessage.builder()
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-bad", "function", "list_tasks", "{}")))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-bad", "list_tasks", "{not-json")))
					.build());
			ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

			ToolResultShrink.Plan plan = ToolResultShrink.plan(history, 20_000, 10_000, Set.of(), limiter);

			assertThat(plan.isChanged()).as("解析失败仍跳过而非伪造结果").isFalse();
			assertThat(plan.messages()).isSameAs(history);
			assertThat(plan.shrunkIds()).isEmpty();
			ILoggingEvent event = appender.list.stream()
				.filter(item -> item.getLevel() == Level.WARN)
				.findFirst()
				.orElseThrow(() -> new AssertionError("缺少 WARN 日志"));
			assertThat(event.getFormattedMessage()).contains("toolCallId=c-bad").doesNotContain("{not-json");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName())
				.isEqualTo("com.example.configmgr.common.CodedIllegalArgumentException");
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void interruptedSummaryCloseStillRestoresInterruptAndLogsThrowable() throws Exception {
		this.properties.getContext().setSummaryTimeout(java.time.Duration.ofSeconds(10));
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ContextSummaryClient client = new ContextSummaryClient(this.properties, (system, user, runtime) -> {
			started.countDown();
			release.await(10, TimeUnit.SECONDS);
			return "<conversation_summary>迟到摘要</conversation_summary>";
		});
		CompletableFuture<String> summary = CompletableFuture.supplyAsync(() -> {
			try {
				return client.summarize("系统", "用户", TestProviderRuntime.runtime());
			}
			catch (Exception ex) {
				throw new CompletionException(ex);
			}
		});
		Logger logger = (Logger) LoggerFactory.getLogger(ContextSummaryClient.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		AtomicBoolean interruptedRestored = new AtomicBoolean();
		Thread closer = null;
		try {
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			closer = new Thread(() -> {
				client.close();
				interruptedRestored.set(Thread.currentThread().isInterrupted());
			}, "task5-summary-closer");
			closer.start();
			Thread.sleep(150L);
			closer.interrupt();
			closer.join(3_000L);

			assertThat(closer.isAlive()).as("中断后 close 不得继续无界等待").isFalse();
			assertThat(interruptedRestored).as("中断标志仍必须恢复").isTrue();
			ILoggingEvent event = appender.list.stream()
				.filter(item -> item.getLevel() == Level.WARN)
				.findFirst()
				.orElseThrow(() -> new AssertionError("缺少 WARN 日志"));
			assertThat(event.getFormattedMessage()).contains("reason=interrupted");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(InterruptedException.class.getName());
		}
		finally {
			release.countDown();
			summary.cancel(true);
			client.close();
			release(logger, appender);
		}
	}

	private static ListAppender<ILoggingEvent> capture(Logger logger) {
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		return appender;
	}

	private static void release(Logger logger, ListAppender<ILoggingEvent> appender) {
		logger.detachAppender(appender);
		appender.stop();
	}

}
