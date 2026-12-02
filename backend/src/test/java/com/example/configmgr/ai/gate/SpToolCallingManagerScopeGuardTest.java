package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.WizardActionGuard;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DC-14 T1/T2 用例（{@code SpToolCallingManager} 的两条新口径，无 Redis、无 Spring 容器）。
 *
 * <ol>
 * <li><b>T1 防线③执行兜底</b>：请求侧没披露（越 scope）的工具调用，即使上游真的发了
 * {@code tool_calls}，也<b>不执行任何副作用</b>（不认领、不执行、不记台账），
 * 只把结构化错误结果（{@link SpToolCallingManager#SCOPE_VIOLATION_CODE}）回填模型；</li>
 * <li><b>T2 两条通道分离</b>：同一个工具结果，回填模型的那一份按
 * {@code app.ai.tool-result.max-rows|max-chars} 截断且带截断标记；进前端帧的那一份是全文。</li>
 * </ol>
 */
class SpToolCallingManagerScopeGuardTest {

    private static final String RUN_ID = "run-scope-guard";

    private static final String TOOL_CALL_ID = "call-guard-1";

    private final RunStore store = mock(RunStore.class);

	{
		// C2：生产读侧已改为 pendingLenient/pendingsLenient；Mockito 桩只需把非抛读口委托给原桩。
		when(this.store.pendingLenient(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pending((String) invocation.getArgument(0),
					(String) invocation.getArgument(1)));
		when(this.store.pendingsLenient(org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pendings((String) invocation.getArgument(0)));
	}


    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final SpToolCallingManager manager = new SpToolCallingManager(this.store, this.registry, this.gate,
            this.toolRegistry, this.codec, this.beacon, this.cancellations, this.limiter, List.of());

    /**
     * 本类各用例都以"上下文匹配"为默认（防线③放行），越 scope 的用例再单独把判据打回 false ——
     * 否则 Mockito 的 boolean 默认值 false 会让所有工具都被拦，测不到各自关心的路径。
     */
    @org.junit.jupiter.api.BeforeEach
    void defaultScopeGuardAllows() {
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
    }

    // ── T1 ──────────────────────────────────────────────────────────────────

    @Test
    void outOfScopeToolIsBlockedWithoutAnySideEffect() {
        stubRun();
        // 本轮上下文是任务中心（page:tasks，无 taskType/step）
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("tasks", null, null, null, null)));
        // 防线③判据：DANGER 的 start_import 只在 task:IMPORT/IMPORT 下披露 ⇒ 本轮不匹配
        when(this.toolRegistry.channelOf("start_import")).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("start_import")).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.isContextMatched(eq("start_import"), any(AiContext.class))).thenReturn(false);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt("start_import", "{\"taskId\":7}"),
                response("start_import", "{\"taskId\":7}"));

        String modelText = toolText(result);
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelText);
        // ① 模型收到结构化错误语义（不是"成功"、也不是空文本）
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
        assertThat(envelope.code()).isEqualTo(SpToolCallingManager.SCOPE_VIOLATION_CODE);
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.retryable()).isFalse();
        assertThat(envelope.target()).containsEntry("taskId", 7);
        assertThat(envelope.message()).startsWith(SpToolCallingManager.SCOPE_VIOLATION_CODE)
                .contains("未执行").contains("page=tasks");
        // ② 副作用为零：既不挂确认门，也不认领、不执行、不记台账
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.store, never()).claimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
        // ③ 待决条目落库为 BLOCKED（跨进程续跑不会把它当"待外部输入"，也不会补执行）
        PendingToolCall saved = capturedPending();
        assertThat(saved.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(saved.getReason()).isEqualTo(SpToolCallingManager.SCOPE_VIOLATION_CODE);
        assertThat(saved.getOutcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
        assertThat(saved.isExecuted()).isFalse();
        // ④ 前端帧如实告知"未执行"（帧 result 仍是原文全文；信封印在模型侧）
        verify(this.emitter).toolResult(any(PendingToolCall.class), eq(false), eq(false), eq(envelope.message()));
    }

    @Test
    void inScopeToolStillGoesThroughConfirmGate() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("import", "IMPORT", "IMPORT", 7L, null)));
        when(this.toolRegistry.channelOf("start_import")).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("start_import")).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.isContextMatched(eq("start_import"), any(AiContext.class))).thenReturn(true);
        when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.REJECTED);
            pending.setExecuted(false);
            pending.setResultText("用户拒绝了该操作，工具未执行。");
            return pending;
        });

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt("start_import", "{\"taskId\":7}"),
                response("start_import", "{\"taskId\":7}")))
            .isInstanceOf(StreamViolationException.class)
            .satisfies(ex -> assertThat(((StreamViolationException) ex).getCode())
                .isEqualTo(StreamViolationException.CANCELLED));

        // 上下文匹配 ⇒ 仍走确认门（防线③只拦越权，用户拒绝则由管理器终止本轮）
        verify(this.gate).awaitDecision(eq(RUN_ID), any(PendingToolCall.class));
    }

    // ── T2 ──────────────────────────────────────────────────────────────────

    @Test
    void longResultIsTruncatedForModelButUntouchedInFrame() {
        stubRun();
        when(this.toolRegistry.channelOf("list_tasks")).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("list_tasks")).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.isContextMatched(eq("list_tasks"), any(AiContext.class))).thenReturn(true);
        // 走"台账复用"路径：结果文本直接来自台账（无需真的委托官方执行）
        String big = IntStream.rangeClosed(1, 250)
            .mapToObj(i -> "- 第 " + i + " 行：字段值 " + i)
            .reduce((a, b) -> a + "\n" + b)
            .orElseThrow();
        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("resultText", big);
        ledger.put("executedBy", "instance-old");
        when(this.store.ledgerFor(RUN_ID, TOOL_CALL_ID)).thenReturn(ledger);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt("list_tasks", "{}"),
                response("list_tasks", "{}"));

        String modelText = toolText(result);
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelText);
        String message = envelope.message();
        // ① 给模型的那一份被截断：只留前 200 行 + 截断标记（原始行数可见）
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.OK.wire());
        assertThat(message).contains(ToolResultLimiter.TRUNCATION_MARKER);
        assertThat(message).contains("原 250 行");
        assertThat(message.lines().count()).isLessThan(big.lines().count());
        assertThat(message).doesNotContain("第 250 行");
        // ② 给前端的那一份（帧）是全文，未被裁剪
        ArgumentCaptor<String> frameText = ArgumentCaptor.forClass(String.class);
        verify(this.emitter).toolResult(any(PendingToolCall.class), eq(true), eq(true), frameText.capture());
        assertThat(frameText.getValue()).isEqualTo(big);
        assertThat(frameText.getValue()).doesNotContain(ToolResultLimiter.TRUNCATION_MARKER);
    }

    // ── 工具安全边界批（2026-10-25 裁决）：只读无确认 / 向导写不误入确认门 ──────────

    /**
     * 只读前端工具越界：仍然"零副作用 + 不发请求帧"。
     *
     * <p>与 DANGER 的差别正是本批要守住的边界：只读工具<b>从不</b>产生确认卡，
     * 它的唯一防线是 scope（披露 + 执行兜底同源）。
     */
    @Test
    void outOfScopeReadFrontendToolIsBlockedWithoutRequestFrame() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("tasks", null, null, null, null)));
        when(this.toolRegistry.channelOf("find_rows")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("find_rows")).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.isContextMatched(eq("find_rows"), any(AiContext.class))).thenReturn(false);
        String args = "{\"defCode\":\"CURRENCY\",\"search\":\"CNY\"}";

        ToolExecutionResult result = this.manager.executeToolCalls(prompt("find_rows", args),
                response("find_rows", args));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
        assertThat(envelope.code()).isEqualTo(SpToolCallingManager.SCOPE_VIOLATION_CODE);
        // 不挂起（既不等确认，也不发前端请求）、不认领、不记台账
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.gate, never()).awaitFrontendResult(anyString(), any(PendingToolCall.class));
        verify(this.emitter, never()).frontendToolRequest(any(PendingToolCall.class), any());
        verify(this.store, never()).claimExecution(anyString(), anyString(), anyString());
        assertThat(capturedPending().getStatus()).isEqualTo(PendingToolCall.BLOCKED);
    }

    /**
     * 向导写（WRITE / FRONTEND）在范围内：走前端挂起等回执，<b>不会</b>变成后端确认卡。
     *
     * <p>这条锁住"风险档只用于如实披露"的口径：把 {@code select_definitions} 标成 WRITE 后，
     * 若哪天有人顺手把通道优先级改成"风险优先"，确认门就会拦住一次表单状态写 —— 那是无意义弹窗。
     */
    @Test
    void inScopeWizardWriteSuspendsAsFrontendWithoutConfirmCard() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, null)));
        when(this.toolRegistry.channelOf("select_definitions")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("select_definitions")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.isContextMatched(eq("select_definitions"), any(AiContext.class))).thenReturn(true);
        when(this.gate.awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.FRONTEND_RESULT);
            pending.setResultText("已选择配置项（CURRENCY、REGION）");
            return pending;
        });
        String args = "{\"codes\":[\"CURRENCY\",\"REGION\"],\"mode\":\"REPLACE\"}";

        this.manager.executeToolCalls(prompt("select_definitions", args), response("select_definitions", args));

        // 请求帧由 ConfirmGate 发（此处 gate 是替身），本类能断言的是"确实进入了前端等待、
        // 而不是确认门等待"—— 这正是"WRITE 档不新增无意义确认卡"的接线证据。
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.gate).awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class));
    }

    /**
     * 新守卫接上之后：非法入参<b>不挂起、不下发</b>，只回填结构化错误（fail-closed）。
     *
     * <p>这是"参数畸形不得进入执行面"的落地断言 —— 与只读/写的分级无关，任何分级都先过这道闸。
     */
    @Test
    void rejectedWizardArgumentsNeverSuspendOrReachTheFrontend() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, null)));
        when(this.toolRegistry.channelOf("select_definitions")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("select_definitions")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.isContextMatched(eq("select_definitions"), any(AiContext.class))).thenReturn(true);
        var definitions = mock(com.example.configmgr.definition.service.DefinitionService.class);
        var definition = new com.example.configmgr.definition.entity.ConfigDefinition();
        definition.setCode("CURRENCY");
        var field = new com.example.configmgr.definition.entity.ConfigField();
        field.setCode("code");
        definition.setFields(List.of(field));
        when(definitions.findByCode("CURRENCY")).thenReturn(definition);
        var guarded = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
                this.beacon, this.cancellations, this.limiter,
                List.of(new WizardActionGuard(definitions, mock(TaskService.class), new TaskSlotResolver())));
        String args = "{\"codes\":[],\"mode\":\"REPLACE\"}";

        ToolExecutionResult result = guarded.executeToolCalls(prompt("select_definitions", args),
                response("select_definitions", args));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.code()).isEqualTo(WizardActionGuard.REJECTED_CODE);
        assertThat(envelope.message()).contains("codes");
        verify(this.gate, never()).awaitFrontendResult(anyString(), any(PendingToolCall.class));
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.emitter, never()).frontendToolRequest(any(PendingToolCall.class), any());
        assertThat(capturedPending().getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
    }

    @Test
    void emptyExportSelectionConfirmStepIsRejectedBeforeFrontend() {
        TaskService tasks = mock(TaskService.class);
        when(tasks.findById(7L)).thenReturn(exportTask(false));
        SpToolCallingManager guarded = wizardManager(tasks);
        stubConfirmStep();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(selectionContext(List.of())));

        ToolExecutionResult result = guarded.executeToolCalls(prompt("confirm_step", "{\"step\":\"EXPORT\"}"),
                response("confirm_step", "{\"step\":\"EXPORT\"}"));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.code()).isEqualTo(WizardActionGuard.REJECTED_CODE);
        assertThat(envelope.message()).contains("尚未选择配置项").contains("select_definitions");
        verify(this.gate, never()).awaitFrontendResult(anyString(), any(PendingToolCall.class));
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.emitter, never()).frontendToolRequest(any(PendingToolCall.class), any());
        assertThat(capturedPending().getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
    }

    @Test
    void selectedExportDefinitionsConfirmStepStillReachesFrontend() {
        TaskService tasks = mock(TaskService.class);
        when(tasks.findById(7L)).thenReturn(exportTask(true));
        SpToolCallingManager guarded = wizardManager(tasks);
        stubConfirmStep();

        ToolExecutionResult result = guarded.executeToolCalls(prompt("confirm_step", "{\"step\":\"EXPORT\"}"),
                response("confirm_step", "{\"step\":\"EXPORT\"}"));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.ok()).isTrue();
        verify(this.gate).awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class));
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void selectedExportPageDraftConfirmStepStillReachesFrontend() {
        TaskService tasks = mock(TaskService.class);
        when(tasks.findById(7L)).thenReturn(exportTask(false));
        SpToolCallingManager guarded = wizardManager(tasks);
        stubConfirmStep();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(selectionContext(List.of("CURRENCY"))));

        ToolExecutionResult result = guarded.executeToolCalls(prompt("confirm_step", "{\"step\":\"EXPORT\"}"),
                response("confirm_step", "{\"step\":\"EXPORT\"}"));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.ok()).isTrue();
        verify(this.gate).awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class));
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    /**
     * 工具名必须参与复核：{@code update_rows} 漏了 {@code set} 时不得被形状推断成"撤销"而放行。
     *
     * <p>旧实现只把 {@code argumentsJson} 交给复核器，{@code SheetWriteGuard} 按"有 search /
     * 有 set / 有 rules / 其余 = 撤销"反推工具名 —— 少一个必填键就会落到"撤销只要求 defCode"
     * 的分支并被放行，闸门形同虚设。本用例锁住"按真名复核"这条接线。
     */
    @Test
    void updateRowsWithoutSetIsRejectedInsteadOfBeingGuessedAsUndo() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("export", "EXPORT", "EXPORT", 7L, null)));
        when(this.toolRegistry.channelOf("update_rows")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("update_rows")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.isContextMatched(eq("update_rows"), any(AiContext.class))).thenReturn(true);
        var guarded = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
                this.beacon, this.cancellations, this.limiter,
                List.of(new com.example.configmgr.ai.tool.SheetWriteGuard()));
        String args = "{\"defCode\":\"CURRENCY\"}";

        ToolExecutionResult result = guarded.executeToolCalls(prompt("update_rows", args),
                response("update_rows", args));

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.code()).isEqualTo("SHEET_ARGUMENTS_REJECTED");
        assertThat(envelope.message()).contains("set");
        verify(this.gate, never()).awaitFrontendResult(anyString(), any(PendingToolCall.class));
        assertThat(capturedPending().getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
    }

    // ── 桩与辅助 ────────────────────────────────────────────────────────────

    private SpToolCallingManager wizardManager(TaskService tasks) {
        var definitions = mock(com.example.configmgr.definition.service.DefinitionService.class);
        return new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
                this.beacon, this.cancellations, this.limiter, List.of(new WizardActionGuard(definitions, tasks, new TaskSlotResolver())));
    }

    private void stubConfirmStep() {
        stubRun();
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, null)));
        when(this.toolRegistry.channelOf("confirm_step")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("confirm_step")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.isContextMatched(eq("confirm_step"), any(AiContext.class))).thenReturn(true);
        when(this.gate.awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.FRONTEND_RESULT);
            pending.setOutcome(ToolOutcome.OK.wire());
            pending.setResultText("已推进到导出向导步骤 EXPORT");
            return pending;
        });
    }

    private static AiContext selectionContext(List<String> selectedDefs) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", "export");
        extra.put("selectedDefs", selectedDefs);
        extra.put("selectionSynced", true);
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, extra);
    }

    private static Task exportTask(boolean selected) {
        Task task = new Task();
        task.setId(7L);
        task.setType(Task.TaskType.EXPORT);
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        if (selected) {
            TaskItem item = new TaskItem();
            item.setTaskId(7L);
            item.setDefCode("CURRENCY");
            task.setItems(List.of(item));
        }
        return task;
    }

    private void stubRun() {
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot(AiContext.of("export", "EXPORT", "EXPORT", 1L, null)));
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
    }

    private static RunSnapshot snapshot(AiContext context) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        return snapshot;
    }

    private static Prompt prompt(String tool, String args) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
            .toolContext(Map.of("runId", RUN_ID))
            .build();
        return new Prompt(List.of(new UserMessage("hi")), options);
    }

    private static ChatResponse response(String tool, String args) {
        AssistantMessage assistant = AssistantMessage.builder()
            .toolCalls(List.of(new AssistantMessage.ToolCall(TOOL_CALL_ID, "function", tool, args)))
            .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private PendingToolCall capturedPending() {
        ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.store).putPending(eq(RUN_ID), captor.capture());
        return captor.getValue();
    }

    private static String toolText(ToolExecutionResult result) {
        return result.conversationHistory()
            .stream()
            .filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
            .map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
            .flatMap(message -> message.getResponses().stream())
            .map(org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse::responseData)
            .findFirst()
            .orElseThrow();
    }

}
