package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class Task5RunLogEvidenceTest {

	@Test
	void warnOnceRepeatUsesParameterizedFormatAndKeepsAlreadyWarnedText() throws Exception {
		RunStore store = mock(RunStore.class);
		FrameStore frames = mock(FrameStore.class);
		SseChatEmitter emitter = new SseChatEmitter("run-warn-once", store, frames, Runnable::run, 4,
			FrameSizeLimiter.MIN_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
		Logger logger = (Logger) LoggerFactory.getLogger(SseChatEmitter.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			Method warnOnce = SseChatEmitter.class.getDeclaredMethod("warnOnce", AtomicBoolean.class, String.class,
				String.class, Object[].class);
			warnOnce.setAccessible(true);
			AtomicBoolean flag = new AtomicBoolean(false);

			RuntimeException failure = new RuntimeException("task5-boom");
			warnOnce.invoke(emitter, flag, "task5 warn runId={}",
				"task5 warn runId={} (already warned) further occurrences may be suppressed",
				new Object[]{"r-1", failure});
			LogRateLimits.clear();
			warnOnce.invoke(emitter, flag, "task5 warn runId={}",
				"task5 warn runId={} (already warned) further occurrences may be suppressed",
				new Object[]{"r-1", failure});

			assertThat(appender.list).hasSize(2);
			assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.WARN);
			assertThat(appender.list.get(0).getFormattedMessage()).isEqualTo("task5 warn runId=r-1");
			assertThat(appender.list.get(1).getLevel()).isEqualTo(Level.WARN);
			assertThat(appender.list.get(1).getFormattedMessage())
				.isEqualTo("task5 warn runId=r-1 (already warned) further occurrences may be suppressed");
			assertThat(appender.list.get(0).getThrowableProxy()).isNotNull();
			assertThat(appender.list.get(0).getThrowableProxy().getClassName())
				.isEqualTo(RuntimeException.class.getName());
			assertThat(appender.list.get(1).getThrowableProxy()).isNotNull();
			assertThat(appender.list.get(1).getThrowableProxy().getClassName())
				.isEqualTo(RuntimeException.class.getName());
			assertThat(appender.list.get(0).getThrowableProxy().getMessage()).isEqualTo("task5-boom");
			assertThat(appender.list.get(1).getThrowableProxy().getMessage()).isEqualTo("task5-boom");
		}
		finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

}
