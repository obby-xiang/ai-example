package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Locale;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * /resume 对 DONE/FAILED/CANCELLED 的终态 outbox 都先 relay；不只 DONE。
 */
class ResumeTerminalOutboxRelayTest {

	private static final String RUN_ID = "run-resume-terminal";

	@Test
	void cancelledTerminalResumeStillRelaysOutboxBeforeReturning() throws Exception {
		ResilientChatService chat = mock(ResilientChatService.class);
		when(chat.relayTerminalOutbox(RUN_ID)).thenReturn(new ResilientChatService.TerminalTranscriptRecovery(true, true));
		ResumeService service = new ResumeService(mock(RunStore.class), mock(RunRegistry.class),
				new MessageJsonCodec(), chat, mock(com.example.configmgr.ai.gate.SpToolCallingManager.class),
				mock(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class), new AiProperties(),
				mock(CancellationRegistry.class), mock(com.example.configmgr.ai.tool.ToolResultLimiter.class));
		Object state = newState(service, RunSnapshot.CANCELLED);

		Object result = ReflectionTestUtils.invokeMethod(service, "terminalResumeResult", state);

		verify(chat).relayTerminalOutbox(RUN_ID);
		org.assertj.core.api.Assertions.assertThat(result).isNotNull();
	}

	private Object newState(ResumeService service, String status) throws Exception {
		Class<?> stateType = Class.forName("com.example.configmgr.ai.run.ResumeService$ResumeState");
		var constructor = stateType.getDeclaredConstructor(ResumeService.class, String.class, String.class,
				com.example.configmgr.ai.run.LeaseService.Lease.class, boolean.class, String.class, Locale.class);
		constructor.setAccessible(true);
		Object state = constructor.newInstance(service, RUN_ID, "resume-key", null, true, "test", Locale.CHINA);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setStatus(status);
		ReflectionTestUtils.setField(state, "snapshot", snapshot);
		return state;
	}

}
