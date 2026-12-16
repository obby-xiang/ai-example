package com.example.configmgr.ai.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class Task5ToolLogEvidenceTest {

	@Test
	void isStructuredStillReturnsFalseAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(TruncationContract.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			assertThat(TruncationContract.isStructured("{bad-json")).isFalse();

			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("textLength=9").doesNotContain("bad-json");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void targetOfStillReturnsEmptyAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ToolResultEnvelope.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Map<String, Object> target = ToolResultEnvelope.targetOf("{bad-json");

			assertThat(target).isEmpty();
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("argumentsLength=9").doesNotContain("bad-json");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void resolveClassStillReturnsNullAndLogsWarnWithThrowable() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(ToolRegistry.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			Method resolveClass = ToolRegistry.class.getDeclaredMethod("resolveClass", String.class);
			resolveClass.setAccessible(true);

			Object resolved = resolveClass.invoke(null, "com.example.configmgr.no.SuchType");

			assertThat(resolved).isNull();
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("className=com.example.configmgr.no.SuchType");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(ClassNotFoundException.class.getName());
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
