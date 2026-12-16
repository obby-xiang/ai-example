package com.example.configmgr.ai.kb;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Task5KbLogEvidenceTest {

	@Test
	void incompleteStillReturnsSameExceptionAndLogsErrorWithBusinessContext() throws Exception {
		KbService service = mock(KbService.class);
		when(service.status()).thenReturn(new KbStatus(true, false, "local", "v1", 0, 0, null, Instant.now(),
				"KB refresh failed; retry later"));
		KbTools tools = new KbTools(service);
		Logger logger = (Logger) LoggerFactory.getLogger(KbTools.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			Method incomplete = KbTools.class.getDeclaredMethod("incomplete", String.class);
			incomplete.setAccessible(true);

			Object thrown = incomplete.invoke(tools, "KB search");

			assertThat((Throwable) thrown).isInstanceOf(IllegalStateException.class)
				.hasMessage("Knowledge base retrieval did not complete; contact the business owner or retry later");
			var errors = appender.list.stream()
				.filter(event -> event.getLevel() == Level.ERROR)
				.collect(Collectors.toList());
			assertThat(errors).hasSize(1);
			ILoggingEvent event = errors.getFirst();
			assertThat(event.getFormattedMessage()).contains("KB search failed").contains("kb index ready=false")
				.contains("lastError=KB refresh failed; retry later");
			assertThat(event.getThrowableProxy()).as("无异常对象的业务故障不得伪造 Throwable").isNull();
		}
		finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

}
