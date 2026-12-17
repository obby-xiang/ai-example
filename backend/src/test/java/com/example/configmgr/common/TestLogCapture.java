package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 测试用日志捕获：读取真实 Logback 事件（含 Throwable），不改生产日志配置。
 */
public final class TestLogCapture implements AutoCloseable {

    private final Logger logger;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    private TestLogCapture(Logger logger) {
        this.logger = logger;
    }

    public static TestLogCapture attachTo(Class<?> type) {
        TestLogCapture capture = new TestLogCapture((Logger) LoggerFactory.getLogger(type));
        capture.appender.start();
        capture.logger.addAppender(capture.appender);
        return capture;
    }

    public List<ILoggingEvent> events() {
        return List.copyOf(this.appender.list);
    }

    public List<ILoggingEvent> events(Level level) {
        return events().stream().filter(event -> event.getLevel() == level).toList();
    }

    public List<String> messages(Level level) {
        return events(level).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    public void detach() {
        this.logger.detachAppender(this.appender);
    }

    @Override
    public void close() {
        detach();
    }
}
