package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * startup/sweep 的既有有界发现面看到终态 outbox 后，直接调用 relay（不驱动模型、不复活终态）。
 */
class StartupTerminalOutboxRelayTest {

	private static final String RUN_ID = "run-startup-outbox";

	@Test
	void terminalOutboxCandidateIsRelayedWithoutModelDrive() throws Exception {
		ResumeService resume = mock(ResumeService.class);
		when(resume.relayTerminalOutbox(RUN_ID)).thenReturn(true);
		StartupResumeRunner runner = new StartupResumeRunner(resume, mock(RunStore.class), new AiProperties(),
				mock(AiAvailability.class));

		Object budget = budget(10, 10);
		Object result = pipelineResult();

		ReflectionTestUtils.invokeMethod(runner, "processTerminalOutbox", RUN_ID, RunSnapshot.DONE,
				1L, 101L, budget, result);

		verify(resume).relayTerminalOutbox(RUN_ID);
		assertThat((List<?>) result.getClass().getDeclaredMethod("resumed").invoke(result)).hasSize(1);
		assertThat((List<?>) result.getClass().getDeclaredMethod("skipped").invoke(result)).isEmpty();
	}

	private static Object budget(int limit, int attempts) throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.StartupResumeRunner$PipelineBudget");
		var constructor = type.getDeclaredConstructor(int.class, int.class, long.class);
		constructor.setAccessible(true);
		return constructor.newInstance(limit, attempts, 180_000L);
	}

	private static Object pipelineResult() throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.StartupResumeRunner$PipelineResult");
		var constructor = type.getDeclaredConstructor(List.class, List.class, List.class, List.class);
		constructor.setAccessible(true);
		return constructor.newInstance(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
	}

}
