package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 宿主已批准 start_export 在 SELECT_DEFS 续跑时的回调解析。
 *
 * <p>只覆盖 {@link SpToolCallingManager#delegateSingle} 这一处执行接缝：宿主条目在
 * SELECT_DEFS 没有披露面，但批准后仍必须能解析到真实工具回调并执行；模型直调与已披露场景不补。
 */
class SpToolCallingManagerHostStartCallbackTest {

	private static final String RUN_ID = "run-host-start";

	private static final String SESSION_ID = "session-host-start";

	private static final long TASK_ID = 7L;

	private static final long JOB_ID = 501L;

	private static final String ARGS = "{\"taskId\":\"7\","
			+ "\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{}}],"
			+ "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ExportLaunchService launchService = mock(ExportLaunchService.class);

	private final SpToolCallingManager manager = new SpToolCallingManager(this.store, mock(RunRegistry.class),
			mock(ConfirmGate.class), this.toolRegistry, mock(MessageJsonCodec.class), new ToolActivityBeacon(),
			mock(CancellationRegistry.class), new ToolResultLimiter(new AiProperties()), List.of(),
			mock(ToolPreflightService.class));

	private ToolCallback startCallback;

	private AtomicReference<Long> createdJobId;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.toolRegistry.forContext(any())).thenReturn(List.of());
		Job job = new Job();
		job.setId(JOB_ID);
		job.setTaskId(TASK_ID);
		job.setJobType(Job.JobType.EXPORT);
		when(this.launchService.launch(any(ExportJobInput.class))).thenReturn(job);
		AiTools tools = new AiTools(mock(DefinitionService.class), mock(TaskService.class), mock(JobService.class));
		tools.setExportLaunchService(this.launchService);
		this.startCallback = Arrays
			.stream(MethodToolCallbackProvider.builder().toolObjects(tools).build().getToolCallbacks())
			.filter(callback -> AiToolNames.START_EXPORT.equals(callback.getToolDefinition().name()))
			.findFirst()
			.orElseThrow();
		when(this.toolRegistry.getCallback(AiToolNames.START_EXPORT)).thenReturn(this.startCallback);
		seedRun();
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	@Test
	void hostApprovedStartExportAtSelectDefsResolvesCallbackAndRunsToolBody() {
		PendingToolCall pending = hostPending();
		Prompt original = prompt(false);

		String text = this.manager.delegateSingle(original, pending);

		assertThat(text).contains("作业 #" + JOB_ID);
		assertThat(this.createdJobId).hasValue(JOB_ID);
		assertThat(((ToolCallingChatOptions) original.getOptions()).getToolCallbacks()).isEmpty();
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class));
	}

	@Test
	void modelInitiatedStartExportIsNotBackfilledAndStaysUnresolvable() {
		PendingToolCall pending = pending("call-model-1", PendingToolCall.APPROVED);
		this.store.putPending(RUN_ID, pending);

		assertThatThrownBy(() -> this.manager.delegateSingle(prompt(false), pending))
			.hasMessageContaining("No ToolCallback found");
		verify(this.toolRegistry, never()).getCallback(AiToolNames.START_EXPORT);
	}

	@Test
	void exportStepExistingStartCallbackIsNotDuplicated() {
		PendingToolCall pending = hostPending();

		String text = this.manager.delegateSingle(prompt(true), pending);

		assertThat(text).contains("作业 #" + JOB_ID);
		verify(this.toolRegistry, never()).getCallback(AiToolNames.START_EXPORT);
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class));
	}

	private void seedRun() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()).toMap());
		this.store.save(snapshot);
	}

	private PendingToolCall hostPending() {
		PendingToolCall pending = pending(ExportStartForm.toolCallId(RUN_ID, TASK_ID), PendingToolCall.APPROVED);
		this.store.putPending(RUN_ID, pending);
		return pending;
	}

	private static PendingToolCall pending(String toolCallId, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(AiToolNames.START_EXPORT);
		pending.setType("function");
		pending.setArguments(ARGS);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(status);
		return pending;
	}

	private Prompt prompt(boolean includeStartCallback) {
		this.createdJobId = new AtomicReference<>();
		Map<String, Object> toolContext = new LinkedHashMap<>();
		toolContext.put("runId", RUN_ID);
		toolContext.put("sessionId", SESSION_ID);
		toolContext.put(PendingToolCall.CREATED_JOB_ID, this.createdJobId);
		List<ToolCallback> callbacks = includeStartCallback ? List.of(this.startCallback) : List.of();
		return new Prompt(List.of(new UserMessage("继续启动导出")), ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(toolContext)
			.build());
	}
}
