package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.ContextFieldGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 返修（Important 3）：{@code /confirm} 与 {@code /frontend-tool-result} 携带的<b>最新工作区上下文</b>
 * 必须在续跑前写进快照，且走与 {@code /chat} 同一套 {@code ContextFieldGate} 消毒。
 *
 * <p>为什么需要：挂起期间用户可以在向导里手动改步骤/勾选，续跑却只读挂起那一刻的快照 ——
 * 模型按旧步骤/旧勾选继续（"提示词承诺了不存在的收敛"）。这条链上没有任何别的写口能拿到页面事实。
 */
class AiControllerWorkspaceContextTest {

	private static final String RUN = "r-ws-ctx";

	private static final String CALL = "c-ws-ctx";

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final RunStore runStore = mock(RunStore.class);

	private final RunContextRefresher contextRefresher = mock(RunContextRefresher.class);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiController controller = controller();

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

	@BeforeEach
	void contextWriteSucceeds() {
		when(this.runStore.isContextUpdatedIfSuspended(any(RunSnapshot.class), any()))
			.thenAnswer(invocation -> {
				RunSnapshot target = invocation.getArgument(0);
				target.setContext(invocation.getArgument(1));
				return true;
			});
	}

	@Test
	void confirmPersistsSanitizedWorkspaceContextBeforeDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true))
			.andExpect(jsonPath("$.runId").value(RUN))
			.andExpect(jsonPath("$.toolCallId").value(CALL))
			.andExpect(jsonPath("$.resumeTriggered").value(false))
			.andExpect(jsonPath("$.resumeOutcome").value("NOT_APPLICABLE"))
			.andExpect(jsonPath("$.wokeInProcessGate").doesNotExist())
			.andExpect(jsonPath("$.storedBy").doesNotExist())
			.andExpect(jsonPath("$.note").doesNotExist());

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getStep()).as("挂起期手动推进到 EXPORT").isEqualTo("EXPORT");
		assertThat(stored.getPage()).isEqualTo("export");
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of());
		assertThat(stored.getExtra().get("selectionSynced")).as("保持布尔原值").isEqualTo(true);
		assertThat(stored.getExtra()).as("未知键（旧 taskSlots）被闸门丢弃，不得覆盖页面事实")
			.doesNotContainKey("taskSlots");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void frontendToolResultPersistsWorkspaceContextBeforeDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getStep()).isEqualTo("EXPORT");
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of());
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void frontendToolResultMergesWorkbookContextAndReplacesOldValues() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		Map<String, Object> serverExtra = new LinkedHashMap<>(AiContext.fromMap(snapshot.getContext()).getExtra());
		serverExtra.put("workbookId", "7:OLD");
		serverExtra.put("workbooks", List.of(Map.of("workbookId", "7:OLD", "defCode", "OLD", "name", "旧工作簿")));
		snapshot.setContext(AiContext.of("excel-editor", "IMPORT", "UPLOAD", 42L, "ACTIVE", serverExtra).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));
		Map<String, Object> clientExtra = new LinkedHashMap<>();
		clientExtra.put("pageId", "excel-editor");
		clientExtra.put("workbookId", "7:NEW");
		clientExtra.put("workbooks", List.of(
				Map.of("workbookId", "7:NEW", "defCode", "NEW", "name", "新工作簿"),
				Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一工作簿")));
		AiChatRequest.Context context = new AiChatRequest.Context("excel-editor", "IMPORT", "UPLOAD", 42L,
				"ACTIVE", clientExtra);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getExtra().get("workbookId")).as("navigate 后回灌的新 workbookId 覆盖旧值").isEqualTo("7:NEW");
		assertThat(stored.getExtra().get("workbooks")).as("workbooks 新列表覆盖旧列表")
			.isEqualTo(List.of(
					Map.of("workbookId", "7:NEW", "defCode", "NEW", "name", "新工作簿"),
					Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一工作簿")));
		assertThat(String.valueOf(stored.getExtra().get("workbooks"))).doesNotContain("7:OLD");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void sameTaskLeavingExcelEditorRemovesStaleWorkbookFactsAndKeepsOtherPageFacts() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		Map<String, Object> serverExtra = new LinkedHashMap<>(AiContext.fromMap(snapshot.getContext()).getExtra());
		serverExtra.put("pageId", "excel-editor");
		serverExtra.put("selectedDefs", List.of("OLD_DEF"));
		serverExtra.put("workbookId", "42:OLD");
		serverExtra.put("workbooks", List.of(Map.of("workbookId", "42:OLD", "defCode", "OLD", "name", "旧工作簿")));
		snapshot.setContext(AiContext.of("excel-editor", "IMPORT", "UPLOAD", 42L, "ACTIVE", serverExtra).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));
		Map<String, Object> clientExtra = new LinkedHashMap<>();
		clientExtra.put("pageId", "export");
		clientExtra.put("selectedDefs", List.of("CURRENCY"));
		clientExtra.put("selectionSynced", true);
		clientExtra.put("dataVersion", 9);
		AiChatRequest.Context context = new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L,
				"ACTIVE", clientExtra);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getPage()).isEqualTo("export");
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra()).doesNotContainKeys("workbookId", "workbooks");
		assertThat(stored.getExtra().get("pageId")).isEqualTo("export");
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		assertThat(stored.getExtra().get("selectionSynced")).isEqualTo(true);
		assertThat(stored.getExtra().get("dataVersion")).isEqualTo(9);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void excelEditorClientMissingWorkbookFactsRemovesStaleServerKeys() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		Map<String, Object> serverExtra = new LinkedHashMap<>(AiContext.fromMap(snapshot.getContext()).getExtra());
		serverExtra.put("pageId", "excel-editor");
		serverExtra.put("workbookId", "42:OLD");
		serverExtra.put("workbooks", List.of(Map.of("workbookId", "42:OLD", "defCode", "OLD", "name", "旧工作簿")));
		snapshot.setContext(AiContext.of("excel-editor", "IMPORT", "UPLOAD", 42L, "ACTIVE", serverExtra).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));
		Map<String, Object> clientExtra = new LinkedHashMap<>();
		clientExtra.put("pageId", "excel-editor");
		clientExtra.put("selectedDefs", List.of("CURRENCY"));
		AiChatRequest.Context context = new AiChatRequest.Context("excel-editor", "IMPORT", "UPLOAD", 42L,
				"ACTIVE", clientExtra);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getExtra()).doesNotContainKeys("workbookId", "workbooks");
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void blankWorkspacePageIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));
		AiChatRequest.Context context = new AiChatRequest.Context("   ", "EXPORT", "EXPORT", 42L, "ACTIVE",
				Map.of("pageId", "export"));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context, null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void nullClientExtraMergesAsEmptyWithoutChangingTaskFacts() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));
		AiChatRequest.Context context = new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L, "ACTIVE", null);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context, null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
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
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null,
					contextWithTask(7L), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(7L);
		assertThat(stored.getExtra()).doesNotContainKey("importMode");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	/** PENDING 缺 context：失败关闭 400，不执行、不写快照；只有版本预检读取一次快照。 */
	@Test
	void missingContextIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, null, null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("SELECT_DEFS");
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	// ── 原任务非空时，其它任务的挂起上下文不得合并或提交 ─────────────────────

	@Test
	void confirmRejectsOtherTaskContextWithoutMergingOrDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
				serverExtra()).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"))
			.andExpect(jsonPath("$.message").value("当前任务已切换，请返回原任务后再处理"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		assertThat(AiContext.fromMap(snapshot.getContext()).getExtra().get("selectedDefs"))
			.isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void frontendToolResultRejectsOtherTaskContextWithoutMergingOrDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
				serverExtra()).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "B-result", null,
					true, "failed", "UI_IGNORED", otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, 42L, 7L);
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void taskListContextIsAlsoRejectedWhenOriginalTaskExists() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));
		AiChatRequest.Context switched = new AiChatRequest.Context("tasks", null, null, null, null,
				Map.of("pageId", "tasks", "selectedDefs", List.of(), "selectionSynced", false));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, switched, null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, null);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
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
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isNull();
		assertThat(AiContext.fromMap(snapshot.getContext()).getExtra().get("selectedDefs"))
			.isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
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
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void pendingArgumentTaskIdTreatsExactIntegralJsonNumberAsSameTask() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7.0}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, contextWithTask(7L), null))))
			.andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(7L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void pendingTaskIdsAcceptOnlyExactPositiveIntegersAcrossArgumentsAndPreflight() throws Exception {
		JsonNode decimal = this.mapper.readTree("{\"taskId\":7.0}");
		Object decimalTaskId = ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId", decimal, "taskId");
		assertThat(decimalTaskId).isEqualTo(7L);
		JsonNode text = this.mapper.readTree("{\"taskId\":\"7\"}");
		Object textTaskId = ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId", text, "taskId");
		assertThat(textTaskId).isEqualTo(7L);
		Map<String, Object> decimalPreflight = Map.of("target", Map.of("taskId", 7.0));
		Object decimalPreflightTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			decimalPreflight);
		assertThat(decimalPreflightTaskId).isEqualTo(7L);
		Map<String, Object> textPreflight = Map.of("target", Map.of("taskId", "7"));
		Object textPreflightTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			textPreflight);
		assertThat(textPreflightTaskId).isEqualTo(7L);

		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId",
			this.mapper.readTree("{\"taskId\":7.5}"), "taskId")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId",
			this.mapper.readTree("{\"taskId\":true}"), "taskId")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId",
			this.mapper.readTree("{\"taskId\":9223372036854775808}"), "taskId"))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("taskId", 7.5)))).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("taskId", true)))).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("taskId", new java.math.BigInteger("9223372036854775808")))))
			.isInstanceOf(IllegalStateException.class);
		Object missingArgument = ReflectionTestUtils.invokeMethod(this.controller, "argumentTaskId",
			this.mapper.readTree("{}"), "taskId");
		assertThat(missingArgument).isNull();
		Object missingPreflight = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId", Map.of());
		assertThat(missingPreflight).isNull();
	}

	@Test
	void nullSnapshotWithoutTaskOrCreateEvidenceFailsClosed() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null,
				Map.of("pageId", "export")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, null, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	/** 相邻：快照原本没有任务绑定 ⇒ 允许采纳客户端任务绑定（新建任务后的首个确认）。 */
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
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of("CURRENCY"));
		extra.put("selectionSynced", true);
		AiChatRequest.Context bound = new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
				extra);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, bound, null))))
			.andExpect(status().isOk());

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getTaskType()).isEqualTo("EXPORT");
		assertThat(stored.getTaskStatus()).isEqualTo("ACTIVE");
		verify(this.contextRefresher).clearTaskScopedState(eq(RUN), any(AiContext.class));
	}

	// ── I-2：只在"决策会被受理"的前置条件下写上下文 ─────────────────────────

	/** 未知 toolCallId ⇒ 409，且<b>一个字节都不写</b>（入口拒绝 = 零副作用）。 */
	@Test
	void unknownToolCallDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(null);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(eq(RUN), eq(CALL), eq(true), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.NOT_FOUND, null, false, null));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isConflict());

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	/** DUPLICATE（条目已被处理过，非 PENDING）⇒ 409，且不写。 */
	@Test
	void duplicateDecisionDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_CONFIRM);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isConflict());

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	/** 错 kind（入口预读命中另一通道的条目）⇒ 409，且不写。 */
	@Test
	void wrongKindEntryDoesNotTouchTheSnapshot() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending(PendingToolCall.KIND_FRONTEND));
		when(this.runStore.instanceId()).thenReturn("inst-a");

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isConflict());

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	/**
	 * RUNNING（或在跑轮）⇒ 不写：本功能只服务挂起期，给在跑轮换上下文会与驱动侧抢同一份快照，
	 * 且可能回退 status/inFlight 等字段（整对象写、后写者赢）。
	 */
	@Test
	void runningRunIsNotRewrittenByWorkspaceContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setStatus(RunSnapshot.RUNNING);
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.runStore.instanceId()).thenReturn("inst-a");
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk());

		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void snapshotAndPendingTaskConflictRejectsAsBadRequestWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void malformedPendingArgumentsRejectAsBadRequestWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{bad");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void malformedSnapshotTaskIdRejectsAsBadRequestWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		Map<String, Object> malformed = new LinkedHashMap<>(snapshot.getContext());
		malformed.put("taskId", "not-a-number");
		snapshot.setContext(malformed);
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void snapshotReadFailureFailsClosedWithoutMismatchSettlement() throws Exception {
		when(this.runStore.get(RUN)).thenThrow(new IllegalStateException("snapshot read failed"));
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		advisedMvc().perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("ILLEGAL_STATE"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void snapshotStateUnavailableReturns503WithoutMismatchSettlement() throws Exception {
		when(this.runStore.get(RUN)).thenReturn(suspendedSnapshot())
			.thenThrow(new AiStateUnavailableException("redis read failed"));
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		advisedMvc().perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void frontendToolResultReadFailureFailsClosedWithoutMismatchSettlement() throws Exception {
		when(this.runStore.get(RUN)).thenThrow(new IllegalStateException("snapshot read failed"));
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		advisedMvc().perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context()))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("ILLEGAL_STATE"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void frontendToolResultStateUnavailableReturns503WithoutMismatchSettlement() throws Exception {
		when(this.runStore.get(RUN)).thenReturn(suspendedSnapshot())
			.thenThrow(new AiStateUnavailableException("redis read failed"));
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		advisedMvc().perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context()))))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void snapshotAndPendingSameTaskEvidenceAllowsWorkspaceMerge() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	@Test
	void contextWriteFailureStillAllowsDecision() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));
		org.mockito.Mockito.doThrow(new IllegalStateException("snapshot save failed"))
			.when(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	// ── 导航切换任务：仅 navigate_to 的目标任务可覆盖旧快照 ─────────────────

	@Test
	void navigateToTaskSwitchFromModelUpdatesSnapshotAndProceeds() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(43L);
		assertThat(AiContext.fromMap(snapshot.getContext()).getExtra().get("selectedDefs")).isEqualTo(List.of());
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void navigateToTaskSwitchFromHostUpdatesSnapshotAndProceeds() throws Exception {
		String hostCall = "host-nav-r-ws-ctx-43";
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, hostCall, 43L);
		pending.setHostIssued(true);
		when(this.runStore.pendingLenient(RUN, hostCall)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(hostCall), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(hostCall, taskContext(43L)))))
			.andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(43L);
		verify(this.gate).submitFrontendResult(eq(RUN), eq(hostCall), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void navigateToTaskSwitchRejectsDifferentTargetContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(44L)))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void navigateToTaskSwitchRejectsNullTargetContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, contextWithTask(null)))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void downloadWithDifferentTaskStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		pending.setName("download_export_files");
		pending.setArguments("{\"taskId\":43}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void generativeFormWithDifferentTaskStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		pending.setArguments("{\"taskId\":43}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void confirmFakeNavigateNameStillRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_CONFIRM, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, taskContext(43L), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	/**
	 * 连续两次导航各用独立 toolCallId 与 pending：A→B 结算后第一条进入终态，
	 * 第二条仍 PENDING 指向 C；最终快照 taskId=C、save 两次，每条各结算一次。
	 */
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
		when(this.gate.submitFrontendResult(eq(RUN), eq(firstCall), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(first));
		when(this.gate.submitFrontendResult(eq(RUN), eq(secondCall), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(second));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(firstCall, taskContext(43L)))))
			.andExpect(status().isOk());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(43L);
		// 第一次结算落库后第一条为终态，第二条仍 PENDING 等待 C 的导航结果。
		first.setStatus(PendingToolCall.APPROVED);
		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(secondCall, taskContext(44L)))))
			.andExpect(status().isOk());

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(44L);
		assertThat(first.getArguments()).isEqualTo("{\"page\":\"export\",\"taskId\":43}");
		assertThat(second.getArguments()).isEqualTo("{\"page\":\"export\",\"taskId\":44}");
		assertThat(second.getStatus()).isEqualTo(PendingToolCall.PENDING);
		verify(this.runStore, times(2)).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, times(1)).submitFrontendResult(eq(RUN), eq(firstCall), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, times(1)).submitFrontendResult(eq(RUN), eq(secondCall), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void purePageNavigationFromTaskToNoTaskIsAllowedWithoutWriteBack() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.NAVIGATE_TO,
			"{\"page\":\"tasks\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, tasksContext()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void purePageNavigationFromNoTaskToNoTaskIsAllowed() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("tasks", null, null, null, null, Map.of("pageId", "tasks")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.NAVIGATE_TO,
			"{\"page\":\"tasks\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, tasksContext()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isNull();
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
	}

	@Test
	void navigateToWithoutTaskIdLandingOnTaskIsRejectedAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.NAVIGATE_TO,
			"{\"page\":\"export\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, 42L, 7L);
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void navigateToWithoutTaskIdWithNoSnapshotTaskLandingOnTaskIsRejected() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("tasks", null, null, null, null, Map.of("pageId", "tasks")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.NAVIGATE_TO,
			"{\"page\":\"export\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isNull();
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, null, 7L);
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void unchangedNavigateContextDoesNotSaveSnapshotTwice() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isOk());
		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isOk());

		verify(this.runStore, times(1)).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	/**
	 * 已处理过的导航结果（非 PENDING）走幂等拒绝：409 {@code DUPLICATE_TOOL_CALL_ID}，
	 * 不写快照，也不再触发第二次结算。
	 */
	@Test
	void processedNavigateResultIsRejectedAsDuplicateWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = navigatePending(PendingToolCall.KIND_FRONTEND, CALL, 43L);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, taskContext(43L)))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"))
			.andExpect(jsonPath("$.duplicate").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, times(1)).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	// ── PENDING 缺/空/非法 context 失败关闭；非 PENDING 幂等先行 ─────────────────

	@Test
	void confirmMissingContextForPendingEntryIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, null, null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void confirmInvalidContextShapeIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		String body = "{\"runId\":\"" + RUN + "\",\"toolCallId\":\"" + CALL + "\",\"approved\":true,"
				+ "\"context\":{\"page\":\"export\",\"taskId\":\"not-a-number\"}}";

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isBadRequest());

		verify(this.runStore, never()).get(RUN);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void confirmContextSanitizeFailureIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		ContextFieldGate failingGate = mock(ContextFieldGate.class);
		when(failingGate.sanitize(any())).thenThrow(new IllegalStateException("invalid context shape"));
		AiController broken = controller();
		ReflectionTestUtils.setField(broken, "contextFieldGate", failingGate);
		MockMvc brokenMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(broken).build();

		brokenMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void frontendToolResultMissingContextForPendingEntryIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void frontendToolResultBlankContextPageIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		AiChatRequest.Context blank = new AiChatRequest.Context(" ", null, null, 42L, null,
				Map.of("pageId", "export"));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, blank))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void frontendToolResultInvalidContextShapeIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		String body = "{\"runId\":\"" + RUN + "\",\"toolCallId\":\"" + CALL + "\",\"result\":\"ok\","
				+ "\"context\":{\"page\":\"export\",\"extra\":\"not-a-map\"}}";

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isBadRequest());

		verify(this.runStore, never()).get(RUN);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void frontendToolResultContextSanitizeFailureIsRejectedWithoutDecisionOrWrite() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pending(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		ContextFieldGate failingGate = mock(ContextFieldGate.class);
		when(failingGate.sanitize(any())).thenThrow(new IllegalStateException("invalid context shape"));
		AiController broken = controller();
		ReflectionTestUtils.setField(broken, "contextFieldGate", failingGate);
		MockMvc brokenMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(broken).build();

		brokenMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, context()))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void confirmNonPendingEntrySkipsContextValidationAndKeepsDuplicateSemantics() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_CONFIRM);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitDecision(eq(RUN), eq(CALL), eq(true), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, null, null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"))
			.andExpect(jsonPath("$.duplicate").value(true));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
		verify(this.gate, times(1)).submitDecision(eq(RUN), eq(CALL), eq(true), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void confirmNonPendingEntryIgnoresOtherTaskContextAndKeepsDuplicateSemantics() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_CONFIRM);
		processed.setStatus(PendingToolCall.REJECTED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitDecision(eq(RUN), eq(CALL), eq(true), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void frontendToolResultNonPendingEntrySkipsContextValidationAndKeepsDuplicateSemantics() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_FRONTEND);
		processed.setStatus(PendingToolCall.EXECUTED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, "ok", null,
					false, null, null, null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"))
			.andExpect(jsonPath("$.duplicate").value(true));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(any(RunSnapshot.class), any());
		verify(this.gate, times(1)).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void frontendToolResultNonPendingEntryIgnoresOtherTaskContextAndKeepsDuplicateSemantics() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall processed = pending(PendingToolCall.KIND_FRONTEND);
		processed.setStatus(PendingToolCall.APPROVED);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(processed);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE, processed, false, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new FrontendToolResultRequest(RUN, CALL, "ok", null, false, null, null, otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	// ── 实时无恢复各卡类上下文对账 ─────────────────────────────────────────────

	@Test
	void hostGenerativeFormWithOtherTaskOrTasksPageContextRejectsAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.GENERATIVE_FORM,
			"{\"form\":{\"mode\":\"SELECT_DEFINITIONS\"}}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, tasksContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, 42L, 7L);
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, 42L, null);
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), anyString(), any(), anyBoolean(), any(),
			any());
	}

	@Test
	void hostGenerativeFormCancelWithOtherTaskContextRejectsAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.GENERATIVE_FORM,
			"{\"form\":{\"mode\":\"SELECT_DEFINITIONS\"}}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new FrontendToolResultRequest(RUN, CALL, null, null,
					true, null, null, otherTaskContext()))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_FRONTEND, 42L, 7L);
		verify(this.gate, never()).submitFrontendResult(eq(RUN), eq(CALL), any(), any(), anyBoolean(), any(), any());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void hostGenerativeFormOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.GENERATIVE_FORM,
			"{\"form\":{\"mode\":\"SELECT_DEFINITIONS\"}}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, context()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void startReviewReadsNestedReviewTaskFromPreflightAndAllowsSameTask() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("tasks", null, null, null, null, Map.of("pageId", "tasks")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = reviewPending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	@Test
	void startReviewWithNestedReviewTaskRejectsOtherTaskAndTasksPageContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = reviewPending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, tasksContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, null);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void startReviewNestedReviewTaskConflictingWithSnapshotRejectsAsBadRequest() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = reviewPending(CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, contextWithTask(43L), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void startReviewCancelWithOtherTaskContextRejectsAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = reviewPending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, false, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), anyBoolean(), any());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void startReviewReturnToOriginalTaskContextIsAllowedAfterMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = reviewPending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, times(1)).submitDecision(RUN, CALL, true, null);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void preflightTaskIdReadsNestedReviewTaskIdWithExactPositiveIntegerValidation() throws Exception {
		Map<String, Object> reviewText = Map.of("target", Map.of("review", Map.of("taskId", "42")));
		Object textTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId", reviewText);
		assertThat(textTaskId).isEqualTo(42L);
		Map<String, Object> reviewNumber = Map.of("target", Map.of("review", Map.of("taskId", 42)));
		Object numberTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId", reviewNumber);
		assertThat(numberTaskId).isEqualTo(42L);
		Map<String, Object> reviewDecimal = Map.of("target", Map.of("review", Map.of("taskId", 42.0)));
		Object decimalTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId", reviewDecimal);
		assertThat(decimalTaskId).isEqualTo(42L);

		Map<String, Object> reviewMissing = Map.of("target", Map.of("review", Map.of()));
		Object missingTaskId = ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId", reviewMissing);
		assertThat(missingTaskId).isNull();
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("review", Map.of("taskId", "7.5")))))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("review", Map.of("taskId", "0")))))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("review", Map.of("taskId", true)))))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("review", Map.of("taskId", "9223372036854775808")))))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(this.controller, "preflightTaskId",
			Map.of("target", Map.of("review", List.of())))).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void excelReadOnlyToolsWithOtherTaskContextAreAllowedWithoutWriteBack() throws Exception {
		for (String name : List.of(AiToolNames.EXCEL_NAVIGATE, AiToolNames.EXCEL_STATE, AiToolNames.EXCEL_FIND)) {
			String call = "c-excel-ro-" + name;
			RunSnapshot snapshot = suspendedSnapshot();
			when(this.runStore.get(RUN)).thenReturn(snapshot);
			PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, call, name,
				"{\"workbookId\":\"42:def\"}");
			when(this.runStore.pendingLenient(RUN, call)).thenReturn(pending);
			when(this.gate.submitFrontendResult(eq(RUN), eq(call), eq("ok"), any(), eq(false), any(), any()))
				.thenReturn(accepted(pending));

			mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
				.content(this.mapper.writeValueAsString(frontendResult(call, otherTaskContext()))))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.accepted").value(true));

			assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
			verify(this.runStore, never()).save(any(RunSnapshot.class));
			verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
			verify(this.gate).submitFrontendResult(eq(RUN), eq(call), eq("ok"), any(), eq(false), any(), any());
			verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		}
	}

	@Test
	void excelReadOnlyToolOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.EXCEL_STATE,
			"{\"workbookId\":\"42:def\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, context()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void excelReadOnlyToolWithTasksPageContextIsAllowedWithoutClearingOwnership() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL, AiToolNames.EXCEL_FIND,
			"{\"workbookId\":\"42:def\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, tasksContext()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void excelWriteConfirmToolsRejectOtherTaskAndTasksPageContext() throws Exception {
		for (String name : List.of(AiToolNames.EXCEL_EDIT, AiToolNames.EXCEL_REPLACE, AiToolNames.EXCEL_HISTORY)) {
			String call = "c-excel-write-" + name;
			RunSnapshot snapshot = suspendedSnapshot();
			when(this.runStore.get(RUN)).thenReturn(snapshot);
			PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, call, name,
				"{\"workbookId\":\"42:def\"}");
			when(this.runStore.pendingLenient(RUN, call)).thenReturn(pending);

			mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
				.content(this.mapper.writeValueAsString(
						new ConfirmRequest(RUN, call, true, null, otherTaskContext(), null))))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
			mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
				.content(this.mapper.writeValueAsString(
						new ConfirmRequest(RUN, call, true, null, tasksContext(), null))))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

			assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
			verify(this.runStore, never()).save(any(RunSnapshot.class));
			verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
			verify(this.gate).settleContextMismatch(RUN, call, PendingToolCall.KIND_CONFIRM, 42L, 7L);
			verify(this.gate).settleContextMismatch(RUN, call, PendingToolCall.KIND_CONFIRM, 42L, null);
			verify(this.gate, never()).submitDecision(eq(RUN), eq(call), anyBoolean(), any());
		}
	}

	@Test
	void excelWriteConfirmOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.EXCEL_EDIT,
			"{\"workbookId\":\"42:def\"}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	@Test
	void startExportRejectsOtherTaskAndTasksPageContextAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = preflightPending(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.START_EXPORT,
			"{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, tasksContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, null);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void startExportOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = preflightPending(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.START_EXPORT,
			"{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	@Test
	void startExportCancelWithOtherTaskContextRejectsAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = preflightPending(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.START_EXPORT,
			"{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, false, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), anyBoolean(), any());
		verify(this.runStore, never()).save(any(RunSnapshot.class));
	}

	@Test
	void startPrecheckRejectsOtherTaskAndTasksPageContextAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = preflightPending(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.START_PRECHECK,
			"{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, tasksContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, null);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void startPrecheckOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = preflightPending(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.START_PRECHECK,
			"{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	// ── 豁免（download / Excel 只读 / create_task）不写回不同任务上下文 ────────────

	@Test
	void createTaskExemptionAllowsOtherTaskContextWithoutWriteBack() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK, "{}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
	}

	@Test
	void createTaskExemptionAllowsTasksPageContextWithoutClearingOwnership() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK, "{}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, tasksContext(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void createTaskExemptionKeepsOriginalOwnershipForFollowingPending() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall create = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK, "{}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(create);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(create));
		PendingToolCall next = preflightPending(PendingToolCall.KIND_CONFIRM, "c-next",
			AiToolNames.START_EXPORT, "{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, "c-next")).thenReturn(next);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isOk());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, "c-next", true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.gate).settleContextMismatch(RUN, "c-next", PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq("c-next"), anyBoolean(), any());
	}

	@Test
	void createTaskContinuationWithOtherTaskContextRejectsAsMismatchWithoutWriteBack() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = continuationCreatePending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskContinuationWithTasksPageContextRejectsAsMismatch() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = continuationCreatePending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, tasksContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, null);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskContinuationWithNoSnapshotTaskDoesNotAdoptOtherTaskContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("tasks", null, null, null, null, Map.of("pageId", "tasks")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = continuationCreatePending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isNull();
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskContinuationOnSameTaskContextIsAllowedAndPersisted() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = continuationCreatePending(CALL, 42L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getStep()).isEqualTo("EXPORT");
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void createTaskContinuationConflictingWithSnapshotRejectsAsBadRequest() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = continuationCreatePending(CALL, 43L);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, contextWithTask(43L), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskContinuationInvalidArgumentsRejectAsBadRequestWithoutSettlement() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":7.5}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(new ConfirmRequest(RUN, CALL, true, null, context(), null))))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskExplicitNullContinuationWithOtherTaskContextIsPureNewExemption() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":null}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void createTaskExplicitNullContinuationWithNoSnapshotTaskAdoptsClientBinding() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		snapshot.setContext(AiContext.of("tasks", null, null, null, null, Map.of("pageId", "tasks")).toMap());
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":null}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitDecision(RUN, CALL, true, null)).thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(7L);
		verify(this.runStore).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitDecision(RUN, CALL, true, null);
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void pendingTaskIdTreatsExplicitNullJsonFieldsAsMissing() {
		PendingToolCall allNull = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskId\":null,\"draftTaskId\":null,\"continuationOfTaskId\":null}");
		Object allNullResult = ReflectionTestUtils.invokeMethod(this.controller, "pendingTaskId", allNull);
		assertThat(allNullResult).isNull();
		PendingToolCall continuationNull = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":null}");
		Object continuationNullResult = ReflectionTestUtils.invokeMethod(this.controller, "pendingTaskId",
			continuationNull);
		assertThat(continuationNullResult).isNull();
	}

	@Test
	void createTaskContinuationNonNullInvalidArgumentsStillRejectAsBadRequest() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		for (String raw : List.of("7.5", "0", "true", "9223372036854775808")) {
			PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":" + raw + "}");
			when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

			mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
				.content(this.mapper.writeValueAsString(
						new ConfirmRequest(RUN, CALL, true, null, context(), null))))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
		}
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void createTaskContinuationWithPreflightTargetTaskRejectsOtherTaskContext() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, CALL, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\"}");
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", "42");
		Map<String, Object> preflight = new LinkedHashMap<>();
		preflight.put("target", target);
		pending.setPreflight(preflight);
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);

		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, CALL, true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).settleContextMismatch(RUN, CALL, PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq(CALL), eq(true), any());
	}

	@Test
	void downloadExemptionAllowsOtherTaskContextWithoutWriteBack() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL,
			AiToolNames.DOWNLOAD_EXPORT_FILES, "{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, otherTaskContext()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		AiContext stored = AiContext.fromMap(snapshot.getContext());
		assertThat(stored.getTaskId()).isEqualTo(42L);
		assertThat(stored.getExtra().get("selectedDefs")).isEqualTo(List.of("CURRENCY"));
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
		verify(this.gate).submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any());
		verify(this.gate, never()).settleContextMismatch(anyString(), anyString(), anyString(), any(), any());
	}

	@Test
	void downloadExemptionAllowsTasksPageContextWithoutClearingOwnership() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_FRONTEND, CALL,
			AiToolNames.DOWNLOAD_EXPORT_FILES, "{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(pending));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, tasksContext()))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		verify(this.runStore, never()).save(any(RunSnapshot.class));
		verify(this.runStore, never()).isContextUpdatedIfSuspended(eq(snapshot), any());
	}

	@Test
	void downloadExemptionKeepsOriginalOwnershipForFollowingPending() throws Exception {
		RunSnapshot snapshot = suspendedSnapshot();
		when(this.runStore.get(RUN)).thenReturn(snapshot);
		PendingToolCall download = pendingTool(PendingToolCall.KIND_FRONTEND, CALL,
			AiToolNames.DOWNLOAD_EXPORT_FILES, "{\"taskId\":42}");
		when(this.runStore.pendingLenient(RUN, CALL)).thenReturn(download);
		when(this.gate.submitFrontendResult(eq(RUN), eq(CALL), eq("ok"), any(), eq(false), any(), any()))
			.thenReturn(accepted(download));
		PendingToolCall next = preflightPending(PendingToolCall.KIND_CONFIRM, "c-next",
			AiToolNames.START_EXPORT, "{\"taskId\":42}", 42L);
		when(this.runStore.pendingLenient(RUN, "c-next")).thenReturn(next);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(frontendResult(CALL, otherTaskContext()))))
			.andExpect(status().isOk());
		assertThat(AiContext.fromMap(snapshot.getContext()).getTaskId()).isEqualTo(42L);
		mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content(this.mapper.writeValueAsString(
					new ConfirmRequest(RUN, "c-next", true, null, otherTaskContext(), null))))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("TASK_CONTEXT_MISMATCH"));

		verify(this.gate).settleContextMismatch(RUN, "c-next", PendingToolCall.KIND_CONFIRM, 42L, 7L);
		verify(this.gate, never()).submitDecision(eq(RUN), eq("c-next"), anyBoolean(), any());
	}

	// ── 夹具扩展 ──────────────────────────────────────────────────────────────

	private static PendingToolCall pendingTool(String kind, String callId, String name, String arguments) {
		PendingToolCall pending = pending(kind);
		pending.setToolCallId(callId);
		pending.setName(name);
		pending.setArguments(arguments);
		return pending;
	}

	private static PendingToolCall continuationCreatePending(String callId, long continuationTaskId) {
		return pendingTool(PendingToolCall.KIND_CONFIRM, callId, AiToolNames.CREATE_TASK,
			"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":" + continuationTaskId + "}");
	}

	private static PendingToolCall preflightPending(String kind, String callId, String name, String arguments,
	                                                long targetTaskId) {
		PendingToolCall pending = pendingTool(kind, callId, name, arguments);
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", targetTaskId);
		Map<String, Object> preflight = new LinkedHashMap<>();
		preflight.put("target", target);
		pending.setPreflight(preflight);
		return pending;
	}

	private static PendingToolCall reviewPending(String callId, long reviewTaskId) {
		PendingToolCall pending = pendingTool(PendingToolCall.KIND_CONFIRM, callId, AiToolNames.START_REVIEW, "{}");
		Map<String, Object> review = new LinkedHashMap<>();
		review.put("taskId", String.valueOf(reviewTaskId));
		review.put("precheckJobId", "9");
		review.put("options", List.of());
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("review", review);
		Map<String, Object> preflight = new LinkedHashMap<>();
		preflight.put("target", target);
		pending.setPreflight(preflight);
		return pending;
	}

	private static AiChatRequest.Context tasksContext() {
		return new AiChatRequest.Context("tasks", null, null, null, null,
				Map.of("pageId", "tasks", "selectedDefs", List.of(), "selectionSynced", false));
	}

	private static PendingToolCall navigatePending(String kind, String callId, long targetTaskId) {
		PendingToolCall pending = pending(kind);
		pending.setToolCallId(callId);
		pending.setName("navigate_to");
		pending.setArguments("{\"page\":\"export\",\"taskId\":" + targetTaskId + "}");
		return pending;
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

	// ── 夹具 ────────────────────────────────────────────────────────────────

	private static AiChatRequest.Context context() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("pageId", "export");
		extra.put("selectedDefs", List.of());
		extra.put("selectionSynced", true);
		// 客户端不可能伪造服务端槽位：闸门按白名单丢弃，页面事实不得被它压掉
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
		snapshot.setSessionId("s-ws-ctx");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
				Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"), "selectionSynced", true)).toMap());
		snapshot.setMessageJson(List.of());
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

	private static ConfirmGate.Submission accepted(PendingToolCall pending) {
		return new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null);
	}

	@Test
	void workspaceWriteSkippedInfoLogsDirectlyTwice() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
				.getLogger(AiController.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
				new ch.qos.logback.core.read.ListAppender<>();
		logs.start();
		logger.addAppender(logs);
		try {
			RunSnapshot snapshot = suspendedSnapshot();
			PendingToolCall pending = pending(PendingToolCall.KIND_CONFIRM);
			when(this.runStore.get(RUN)).thenReturn(snapshot);
			when(this.runStore.isContextUpdatedIfSuspended(eq(snapshot), any())).thenReturn(false);
			ReflectionTestUtils.invokeMethod(this.controller, "applyWorkspaceContext", RUN, context(), pending,
					PendingToolCall.KIND_CONFIRM);
			ReflectionTestUtils.invokeMethod(this.controller, "applyWorkspaceContext", RUN, context(), pending,
					PendingToolCall.KIND_CONFIRM);
			java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> events = java.util.List.copyOf(logs.list);
			assertThat(events.stream().filter(event -> event.getLevel() == ch.qos.logback.classic.Level.INFO
					&& event.getFormattedMessage().contains("workspace context write skipped"))).hasSize(2);
		}
		finally {
			logger.detachAppender(logs);
			logs.stop();
		}
	}

	private MockMvc advisedMvc() {
		var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
		ResourceBundleMessageSource source = new ResourceBundleMessageSource();
		source.setBasename("messages");
		source.setDefaultEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
		source.setFallbackToSystemLocale(false);
		beans.registerSingleton(org.springframework.context.MessageSource.class.getName(), source);
		GlobalExceptionHandler handler = new GlobalExceptionHandler(
				new ErrorBodyFactory(beans.getBeanProvider(org.springframework.context.MessageSource.class)));
		return com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller)
			.setControllerAdvice(handler)
			.build();
	}

	private AiController controller() {
		AiController built = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(SessionGate.class), this.gate,
				this.runStore, mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(built, "contextFieldGate", new ContextFieldGate());
		ReflectionTestUtils.setField(built, "runContextRefresher", this.contextRefresher);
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

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
