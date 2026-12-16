package com.example.configmgr.ai.tenant;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class Task5TenantLogEvidenceTest {

	@Test
	void parseIndexMemberStillTreatsNonNumericIdentityAsUnownedAndLogsWarn() {
		Logger logger = (Logger) LoggerFactory.getLogger(RunKeyScope.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			RunKeyScope.IndexRef ref = RunKeyScope.parseIndexMember("tenant-x/user-y/run-1");

			assertThat(ref).isNull();
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("memberLength=21")
				.doesNotContain("tenant-x")
				.doesNotContain("user-y");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NumberFormatException.class.getName());
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void parseScopedKeyStillTreatsNonNumericIdentityTagAsUnownedAndLogsWarn() {
		Logger logger = (Logger) LoggerFactory.getLogger(RunKeyScope.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			RunKeyScope.RunRef ref = RunKeyScope.parseScopedKey("ai:run:", "ai:run:{tenant-x:user-y:run:r1}");

			assertThat(ref).isNull();
			ILoggingEvent event = singleWarn(appender);
			assertThat(event.getFormattedMessage()).contains("prefixLength=7").contains("keyLength=31")
				.doesNotContain("tenant-x")
				.doesNotContain("user-y");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NumberFormatException.class.getName());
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
