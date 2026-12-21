package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.resultview.ListTasksResultViewProvider;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    @Test
    void directBLogEmitsTwiceWithSameMessageAndThrowableLast() {
        TaskService taskService = mock(TaskService.class);
        RuntimeException failure = new RuntimeException("db down");
        when(taskService.findAll()).thenThrow(failure);
        ListTasksResultViewProvider provider = new ListTasksResultViewProvider(taskService, new AiProperties());
        Logger logger = (Logger) LoggerFactory.getLogger(ListTasksResultViewProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            provider.build("call-1", "list_tasks", "");
            provider.build("call-1", "list_tasks", "");

            assertThat(appender.list).hasSize(2);
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("list_tasks view build failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(RuntimeException.class.getName());
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("db down");
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
