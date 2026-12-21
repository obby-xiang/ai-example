package com.example.configmgr.ai.resultview;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class Task5ResultViewLogEvidenceTest {

	private final TaskService taskService = mock(TaskService.class);

	@Test
	void unparseableTaskIdRowStillYieldsNoViewAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ListTasksResultViewProvider.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			ListTasksResultViewProvider provider = new ListTasksResultViewProvider(this.taskService, new AiProperties());

			ResultView view = provider.build("call-bad-id", "list_tasks",
				"- #not-a-number [EXPORT] 标题 步骤:EXPORT 状态:ACTIVE", true);

			assertThat(view).isNull();
			var warns = appender.list.stream()
				.filter(event -> event.getLevel() == Level.WARN)
				.collect(Collectors.toList());
			assertThat(warns).hasSize(1);
			ILoggingEvent event = warns.getFirst();
			assertThat(event.getFormattedMessage()).contains("toolCallId=call-bad-id")
				.doesNotContain("not-a-number")
				.doesNotContain("标题");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NumberFormatException.class.getName());
		}
		finally {
			release(logger, appender);
		}
	}

	@Test
	void byteSizingFailureStillDegradesAndLogsWarnWithThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ResultViews.class);
		ListAppender<ILoggingEvent> appender = capture(logger);
		try {
			List<ResultViewColumn> columns = List.of(
				ResultViewColumn.of("name", ResultViewColumnType.STRING, "名称", 10));
			List<Map<String, Object>> rows = List.of(Map.of("name", new ExplodingValue()));

			ResultView view = ResultViews.table("rv-boom", "标题", columns, rows, "fallback", "test", 1024, 1);

			assertThat(view.status()).isEqualTo(ResultViewStatus.ERROR);
			assertThat(view.kind()).isEqualTo(ResultViewKind.TEXT);
			var warns = appender.list.stream()
				.filter(event -> event.getLevel() == Level.WARN)
				.collect(Collectors.toList());
			assertThat(warns).isNotEmpty();
			ILoggingEvent event = warns.getFirst();
			assertThat(event.getFormattedMessage()).contains("viewId=rv-boom").contains("source=test");
			assertThat(event.getThrowableProxy()).isNotNull();
		}
		finally {
			release(logger, appender);
		}
	}

	public static final class ExplodingValue {

		public String getBoom() {
			throw new IllegalStateException("serialization boom");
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
