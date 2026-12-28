package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class LogOutputBehaviorTest {

    @Test
    void sseWriteCallbackErrorIsRateLimitedAndKeepsThrowableLast() {
        LogRateLimits.clear();
        Logger logger = (Logger) LoggerFactory.getLogger(SseWriteBudget.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Consumer<SseWriteBudget.Result> callback = result -> {
                throw new RuntimeException("callback failure");
            };
            SseWriteBudget.Result result = new SseWriteBudget.Result(SseWriteBudget.Outcome.SENT, null);
            ReflectionTestUtils.invokeMethod(SseWriteBudget.class, "notifyDone", callback, result);
            ReflectionTestUtils.invokeMethod(SseWriteBudget.class, "notifyDone", callback, result);

            assertThat(appender.list).hasSize(1);
            ILoggingEvent event = appender.list.getFirst();
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo(
                    "SSE write completion callback failed, further delivery on this connection may stall further occurrences may be suppressed");
            assertThat(event.getThrowableProxy()).isNotNull();
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(RuntimeException.class.getName());
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("callback failure");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            LogRateLimits.clear();
        }
    }

}
