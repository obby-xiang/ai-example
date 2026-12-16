package com.example.configmgr.ai.slot;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Task5SlotLogEvidenceTest {

	private static final long TASK_ID = 42L;

	@Test
	void missingTaskStillKeepsCreateTaskCandidatesAndLogsWarnWithThrowable() {
		TaskService taskService = mock(TaskService.class);
		ResourceNotFoundException missing = ResourceNotFoundException.of("Task", TASK_ID);
		when(taskService.findById(any())).thenThrow(missing);
		TaskSlotResolver resolver = new TaskSlotResolver(taskService);
		Logger logger = (Logger) LoggerFactory.getLogger(TaskSlotResolver.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			Map<String, Object> extra = new java.util.LinkedHashMap<>();
			extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("CURRENCY"));
			extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);
			AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

			TaskSlots slots = resolver.resolve(context, null, List.of());

			assertThat(slots.defCodes()).containsExactly("CURRENCY");
			var warns = appender.list.stream()
				.filter(event -> event.getLevel() == Level.WARN)
				.collect(Collectors.toList());
			assertThat(warns).hasSize(1);
			ILoggingEvent event = warns.getFirst();
			assertThat(event.getFormattedMessage()).contains("task #42 not found");
			assertThat(event.getThrowableProxy()).isNotNull();
			assertThat(event.getThrowableProxy().getClassName()).isEqualTo(missing.getClass().getName());
		}
		finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

}
