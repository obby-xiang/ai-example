package com.example.configmgr.ai.history;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.run.PendingToolCall;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class Task5HistoryLogEvidenceTest {

	@Test
	void isJsonObjectDocumentStillReturnsFalseAndLogsWarnWithThrowable() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(TranscriptEntries.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Method method = TranscriptEntries.class.getDeclaredMethod("isJsonObjectDocument", String.class);
			method.setAccessible(true);

			Object result = method.invoke(null, "not-json-at-all");

			assertThat(result).isEqualTo(false);
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("textLength=15").doesNotContain("not-json-at-all");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void confirmedExportValuesStillReturnsNullAndLogsWarnWithThrowable() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(TranscriptEntries.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Method method = TranscriptEntries.class.getDeclaredMethod("confirmedExportValues", String.class);
			method.setAccessible(true);

			Object result = method.invoke(null, "{bad-arguments");

			assertThat(result).isNull();
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("argumentsLength=14").doesNotContain("bad-arguments");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void factsOfStillReturnsDefaultFactsAndLogsWarnWithThrowable() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(TranscriptEntries.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Method method = TranscriptEntries.class.getDeclaredMethod("factsOf", PendingToolCall.class, String.class);
			method.setAccessible(true);

			Object result = method.invoke(null, null, "{bad-envelope");

			assertThat(result).hasFieldOrPropertyWithValue("code", null)
				.hasFieldOrPropertyWithValue("truncated", null);
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("responseLength=13").doesNotContain("bad-envelope");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	private static ILoggingEvent singleWarn(ListAppender<ILoggingEvent> appender) {
		var warns = appender.list.stream()
			.filter(event -> event.getLevel() == Level.WARN)
			.collect(Collectors.toList());
		assertThat(warns).hasSize(1);
		return warns.getFirst();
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
