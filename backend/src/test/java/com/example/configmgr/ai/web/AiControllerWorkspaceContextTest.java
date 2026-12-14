package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.ContextFieldGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.ResumeCommand;
import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.job.service.JobWatchdog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B3d：{@code /confirm} 与 {@code /frontend-tool-result} 的工作区上下文写回。
 *
 * <p>新链 {@code /confirm} 走 {@link RecoveryCoordinator#execute}；测试同时锁定
 * {@link ConfirmRequest#context()} 必须进入快照/执行链，不得被控制器丢弃。
 */
class AiControllerWorkspaceContextTest {

	private static final String SESSION = "s-ws-ctx";

	private static final String RUN = "s-ws-ctx.0cc175b9-c0f1-36a8-b1c3-99e269772661";

	private static final String CALL = "c-ws-ctx";

	private static final String CARD = "tool:c-ws-ctx";

	private static final int VERSION = 1;

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

	private final RunStore runStore = mock(RunStore.class);

	private final RunContextRefresher contextRefresher = mock(RunContextRefresher.class);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiController controller = controller();

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void contextWriteSucceeds() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		// 现有夹具按 lenient 读口铺设；/confirm 已改严格读口，统一把严格读取映射到同一夹具。
		// 需要验证严格读取失败的用例会在各自方法内覆盖 runStore.pending(...)。
		when(this.runStore.pending(anyString(), anyString()))
			.thenAnswer(invocation -> this.runStore.pendingLenient(invocation.getArgument(0),
				invocation.getArgument(1)));
		when(this.runStore.isContextUpdatedIfSuspended(any(RunSnapshot.class), any()))
			.thenAnswer(invocation -> {
				RunSnapshot target = invocation.getArgument(0);
				target.setContext(invocation.getArgument(1));
				return true;
			});
		stubOutcome("APPROVED");
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void confirmPersistsSanitizedWorkspaceContextBeforeDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		when(this.runStore.instanceId()).thenReturn("inst-a");

		performConfirm(context()).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.outcome").value("APPROVED"));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getStep()).isEqualTo("EXPORT");
		assertThat(stored.getPage()).isEqualTo("export");
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of());
		assertThat(stored.getExtra()).doesNotContainKey("taskSlots");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.coordinator).execute(eq(SESSION), eq(RUN), any(ResumeCommand.class));
	}

	@Test
	void frontendToolResultPersistsWorkspaceContextBeforeDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		stubFrontend(pending);

		performFrontend(frontendResult(CALL, context())).andExpect(status().isOk());

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getStep()).isEqualTo("EXPORT");
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of());
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void blankWorkspacePageSkipsWriteBackButKeepsDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		when(this.runStore.instanceId()).thenReturn("inst-a");
		AiChatRequest.Context blank = new AiChatRequest.Context("   ", "EXPORT", "EXPORT", 42L, "ACTIVE",
				Map.of("pageId", "export"));

		performConfirm(blank).andExpect(status().isAccepted());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void nullClientExtraMergesAsEmptyWithoutChangingTaskFacts() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		when(this.runStore.instanceId()).thenReturn("inst-a");
		AiChatRequest.Context context = new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L, "ACTIVE", null);

		performConfirm(context).andExpect(status().isAccepted());

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, Object>> merged = ArgumentCaptor.forClass(Map.class);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), merged.capture());
		assertThat(AiContext.fromMap(merged.getValue()).getTaskId()).isEqualTo(42L);
	}

	@Test
	void nullServerTaskWithCreateTaskEntryLetsClientTaskSwitchClearImportMode() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, "ACTIVE",
				Map.of("pageId", "export", "importMode", "MERGE")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setName(AiToolNames.CREATE_TASK);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.runStore.isContextUpdatedIfSuspended(eq(snapshot), any())).thenReturn(true);

		performConfirm(contextWithTask(7L)).andExpect(status().isAccepted());

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(7L);
		assertThat(stored.getExtra()).doesNotContainKey("importMode");
	}

	@Test
	void legacyRequestWithoutContextDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		when(this.runStore.instanceId()).thenReturn("inst-a");

		performConfirm(null).andExpect(status().isAccepted());

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("SELECT_DEFS");
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void confirmRejectsOtherTaskContextWithoutMergingOrDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", serverExtra()).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));

		performConfirm(otherTaskContext()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void frontendToolResultRejectsOtherTaskContextWithoutMergingOrDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", serverExtra()).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_FRONTEND));

		performFrontend(frontendResult(CALL, otherTaskContext())).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).submitFrontendResult(anyString(), anyString(), anyString(), any(), eq(false),
				any(), any(), any(), any());
	}

	@Test
	void taskListContextIsAlsoRejectedWhenOriginalTaskExists() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		AiChatRequest.Context switched = new AiChatRequest.Context("tasks", null, null, null, null,
				Map.of("pageId", "tasks", "selectedDefs", List.of(), "selectionSynced", false));

		performConfirm(switched).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void nullSnapshotDoesNotHidePendingTaskEvidenceWhenRequestTargetsAnotherTask() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"))).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performConfirm(otherTaskContext()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isNull();
	}

	@Test
	void nullSnapshotWithPendingSameTaskEvidenceAllowsWorkspaceMerge() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performConfirm(context()).andExpect(status().isAccepted());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void nullSnapshotWithoutTaskOrCreateEvidenceFailsClosed() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));

		performConfirm(otherTaskContext()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void clientTaskBindingIsAdoptedOnlyWhenSnapshotHasNone() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setName("create_task");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");

		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of("CURRENCY"));
		extra.put("selectionSynced", true);
		AiChatRequest.Context bound = new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", 42L,
				"ACTIVE", extra);

		performConfirm(bound).andExpect(status().isAccepted());

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getTaskType()).isEqualTo("EXPORT");
		assertThat(stored.getTaskStatus()).isEqualTo("ACTIVE");
		verify(this.contextRefresher).clearTaskScopedState(eq(RUN), any(AiContext.class));
	}

	@Test
	void unknownToolCallDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(null);
		stubOutcome("NOT_FOUND");

		performConfirm(context()).andExpect(status().isNotFound());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
	}

	@Test
	void pendingReadFailureReturnsUnavailableBeforeWorkspaceWriteOrDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pending(eq(RUN), eq(CALL)))
			.thenThrow(new AiStateUnavailableException("pending read failed"));

		performConfirm(context()).andExpect(status().isServiceUnavailable());

		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
		verify(this.coordinator, never()).execute(anyString(), anyString(), any());
	}

	@Test
	void frontendPendingGuardReadFailureReturnsUnavailableBeforeWorkspaceWriteOrSubmit() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		stubFrontend(pending);
		when(this.runStore.pending(eq(RUN), eq(CALL)))
			.thenThrow(new AiStateUnavailableException("decided guard read failed"));

		performFrontend(frontendResult(CALL, context())).andExpect(status().isServiceUnavailable());

		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
		verify(this.gate, never()).submitFrontendResult(anyString(), anyString(), any(), any(), eq(false), any(), any(),
			any(), any());
	}

	@Test
	void duplicateDecisionDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_CONFIRM);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		stubOutcome("ALREADY_SETTLED");

		performConfirm(context()).andExpect(status().isOk());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
	}

	@Test
	void wrongKindEntryDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_FRONTEND));
		stubOutcome("STALE_CARD");

		performConfirm(context()).andExpect(status().isConflict());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
	}

	@Test
	void runningRunIsNotRewrittenByWorkspaceContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setStatus(RunSnapshot.RUNNING);
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));

		performConfirm(context()).andExpect(status().isAccepted());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
	}

	@Test
	void snapshotAndPendingTaskConflictRejectsEvenWhenRequestMatchesPending() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performConfirm(otherTaskContext()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void malformedPendingArgumentsRejectInsteadOfFallingBackToSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{bad");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performConfirm(context()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void malformedSnapshotTaskIdRejectsWithoutDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		Map<String, Object> malformed = new LinkedHashMap<>(snapshot.getContext());
		malformed.put("taskId", "not-a-number");
		snapshot.setContext(malformed);
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));

		performConfirm(context()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void snapshotReadFailureRejectsWithoutDecision() throws Exception {
		when(this.runStore.get(RUN)).thenThrow(new IllegalStateException("snapshot read failed"));
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));

		performConfirm(context()).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void snapshotAndPendingSameTaskEvidenceAllowsWorkspaceMerge() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performConfirm(context()).andExpect(status().isAccepted());
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.coordinator).execute(eq(SESSION), eq(RUN), any(ResumeCommand.class));
	}

	@Test
	void contextWriteFailureStillAllowsDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_CONFIRM));
		org.mockito.Mockito.doThrow(new IllegalStateException("snapshot save failed"))
			.when(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());

		performConfirm(context()).andExpect(status().isAccepted());
		verify(this.coordinator).execute(eq(SESSION), eq(RUN), any(ResumeCommand.class));
	}

	@Test
	void navigateToTaskSwitchFromModelUpdatesSnapshotAndProceeds() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		stubFrontend(pending);

		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(43L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void navigateToTaskSwitchFromHostUpdatesSnapshotAndProceeds() throws Exception {
		String hostCall = "host-nav-r-ws-ctx-43";
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, hostCall, 43L);
		pending.setHostIssued(true);
		when(this.runStore.pendingLenient(RUN, hostCall)).thenReturn(pending);
		stubFrontend(pending);

		performFrontend(frontendResult(hostCall, taskContext(43L))).andExpect(status().isOk());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(43L);
	}

	@Test
	void navigateToTaskSwitchRejectsDifferentTargetContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(
				navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L));

		performFrontend(frontendResult(CALL, taskContext(44L))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
	}

	@Test
	void navigateToTaskSwitchRejectsNullTargetContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(
				navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L));

		performFrontend(frontendResult(CALL, contextWithTask(null))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
	}

	@Test
	void downloadWithDifferentTaskStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		pending.setName("download_export_files");
		pending.setArguments("{\"taskId\":43}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
	}

	@Test
	void generativeFormWithDifferentTaskStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		pending.setArguments("{\"taskId\":43}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
	}

	@Test
	void confirmFakeNavigateNameStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(
				navigatePending(PendingToolCall.KIND_CONFIRM, CALL, 43L));

		performConfirm(taskContext(43L)).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
	}

	@Test
	void navigateToTaskSwitchChainUpdatesSnapshotTwice() throws Exception {
		String firstCall = "c-ws-ctx-nav-a";
		String secondCall = "c-ws-ctx-nav-b";
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall first = navigatePending(PendingToolCall.KIND_FRONTEND, firstCall, 43L);
		PendingToolCall second = navigatePending(PendingToolCall.KIND_FRONTEND, secondCall, 44L);
		when(this.runStore.pendingLenient(RUN, firstCall)).thenReturn(first);
		when(this.runStore.pendingLenient(RUN, secondCall)).thenReturn(second);
		stubFrontend(first);
		stubFrontend(second);

		performFrontend(frontendResult(firstCall, taskContext(43L))).andExpect(status().isOk());
		first.setStatus(PendingToolCall.APPROVED);
		performFrontend(frontendResult(secondCall, taskContext(44L))).andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(44L);
		verify(this.runStore, times(2)).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void purePageNavigationWithoutContextKeepsOptionalFieldSemantics() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		pending.setName("navigate_to");
		pending.setArguments("{\"page\":\"settings_ai\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		stubFrontend(pending);

		performFrontend(new FrontendToolResultRequest(RUN, CALL, "ok", null, false, null, null, null))
			.andExpect(status().isOk());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
	}

	@Test
	void unchangedNavigateContextDoesNotSaveSnapshotTwice() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		stubFrontend(pending);

		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isOk());
		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isOk());
		verify(this.runStore, times(1)).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void processedNavigateResultIsRejectedAsDuplicateWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any(),
				isNull(), isNull()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		performFrontend(frontendResult(CALL, taskContext(43L))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"))
			.andExpect(jsonPath("$.duplicate").value(true));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	private org.springframework.test.web.servlet.ResultActions performConfirm(AiChatRequest.Context context)
			throws Exception {
		return this.mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(confirm(context))));
	}

	private org.springframework.test.web.servlet.ResultActions performFrontend(FrontendToolResultRequest request)
			throws Exception {
		return this.mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(request)));
	}

	private static ConfirmRequest confirm(AiChatRequest.Context context) {
		return new ConfirmRequest(SESSION, RUN, CARD, ResumeDecision.APPROVE, VERSION, "approved", context, null);
	}

	private void stubOutcome(String outcome) {
		when(this.coordinator.execute(eq(SESSION), eq(RUN), any(ResumeCommand.class)))
			.thenReturn(new RecoveryExecutionResult(outcome, null, SESSION, RUN, null, CARD,
					PendingStatus.APPROVED));
	}

	private void stubFrontend(PendingToolCall pending) {
		when(this.gate.submitFrontendResult(eq(RUN), anyString(), eq("ok"), any(), eq(false), any(), any(),
				isNull(), isNull()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, false, null));
	}

	private AiController controller() {
		AiController built = new AiController(mock(AiAvailability.class), mock(ObjectProvider.class),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), this.gate, this.runStore,
				mock(RunRegistry.class), mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(JobWatchdog.class));
		ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(built, "contextFieldGate", new ContextFieldGate());
		ReflectionTestUtils.setField(built, "runContextRefresher", this.contextRefresher);
		ReflectionTestUtils.setField(built, "recoveryCoordinator", this.coordinator);
		ResourceBundleMessageSource source = new ResourceBundleMessageSource();
		source.setBasename("messages");
		source.setDefaultEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
		source.setFallbackToSystemLocale(false);
		var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
		beans.registerSingleton(org.springframework.context.MessageSource.class.getName(), source);
		ReflectionTestUtils.setField(built, "errorBodyFactory",
				new com.example.configmgr.common.ErrorBodyFactory(
						beans.getBeanProvider(org.springframework.context.MessageSource.class)));
		return built;
	}

	private static FrontendToolResultRequest frontendResult(String callId, AiChatRequest.Context context) {
		return new FrontendToolResultRequest(RUN, callId, "ok", null, false, null, null, context);
	}

	private static AiChatRequest.Context taskContext(long taskId) {
		return contextWithTask(taskId);
	}

	private static AiChatRequest.Context contextWithTask(Long taskId) {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of());
		extra.put("selectionSynced", true);
		return new AiChatRequest.Context("export", "EXPORT", "EXPORT", taskId, "ACTIVE", extra);
	}

	private static AiChatRequest.Context context() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of());
		extra.put("selectionSynced", true);
		extra.put("taskSlots", Map.of("defCodes", List.of("STALE")));
		return new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L, "ACTIVE", extra);
	}

	private static AiChatRequest.Context otherTaskContext() {
		return new AiChatRequest.Context("import", "IMPORT", "PRECHECK", 7L, "ACTIVE",
				Map.of("pageId", "import", "selectedDefs", List.of("OTHER"), "selectionSynced", false));
	}

	private static Map<String, Object> serverExtra() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of("CURRENCY"));
		extra.put("selectionSynced", true);
		extra.put("importMode", "MERGE");
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY")).toMap());
		return extra;
	}

	private static RunSnapshot suspendedSnapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN);
		snapshot.setSessionId(SESSION);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
				Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"), "selectionSynced", true)).toMap());
		return snapshot;
	}

	private static PendingToolCall pending(String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL);
		pending.setName("generative_form");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(kind);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static PendingToolCall navigatePending(String kind, String callId, long targetTaskId) {
		PendingToolCall pending = pending(kind);
		pending.setToolCallId(callId);
		pending.setName("navigate_to");
		pending.setArguments("{\"page\":\"export\",\"taskId\":" + targetTaskId + "}");
		return pending;
	}

}
