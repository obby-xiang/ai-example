package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpToolCallingManagerMixedFrontendTranscriptTest {

    private static final String RUN_ID = "run-mixed-frontend-transcript";

    private static final String SESSION_ID = "s-mixed-frontend-transcript";

    private static final String REJECT_MARKER = "\"maxRows\":21";

    private static final String EXCEL_REJECT_CODE = "EXCEL_TOOL_ARGUMENTS_REJECTED";

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final StoreFrameStore frames = new StoreFrameStore(this.store);

    private final AiProperties properties = new AiProperties();

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

    private final Map<String, TranscriptEntry> persisted = new LinkedHashMap<>();

    private final AtomicInteger appendCalls = new AtomicInteger();

    private final AtomicInteger removedCalls = new AtomicInteger();

    private AutoResolveEmitter emitter;

    private ConfirmGate gate;

    private SpToolCallingManager manager;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
        });
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf("excel_state")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("excel_state")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.channelOf("generative_form")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(this.toolRegistry.riskOf("generative_form")).thenReturn(ToolMeta.RiskLevel.WRITE);
        when(this.toolRegistry.channelOf("list_tasks")).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("list_tasks")).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
            this.appendCalls.incrementAndGet();
            List<TranscriptEntry> entries = invocation.getArgument(3);
            for (TranscriptEntry entry : entries) {
                this.persisted.put(entry.entryId(), entry);
            }
            return true;
        });
        when(this.transcript.isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
            this.removedCalls.incrementAndGet();
            return true;
        });
        this.emitter = new AutoResolveEmitter(RUN_ID, this.store, this.frames, this.properties);
        RunRegistry registry = new RunRegistry(this.store, this.properties, this.frames, null, null, null) {
            @Override
            public SseChatEmitter of(String runId) {
                return SpToolCallingManagerMixedFrontendTranscriptTest.this.emitter;
            }

            @Override
            public SseChatEmitter find(String runId) {
                return SpToolCallingManagerMixedFrontendTranscriptTest.this.emitter;
            }
        };
        this.gate = new ConfirmGate(this.store, registry, this.properties, this.cancellations, this.beacon,
                List.of());
        this.emitter.bindGate(this.gate);
        this.manager = SpToolCallingManagerTestFactory.create(this.store, registry, this.gate, this.toolRegistry,
                this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
                List.of(excelStateGuard(), generativeFormGuard()), null, null, null, null, this.properties);
        this.manager.setConversationTranscriptStore(this.transcript);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setCreatedAtMs(500L);
        snapshot.setTurnStartedAtMs(600L);
        snapshot.setRequestText("请执行批量前端工具");
        snapshot.setContext(AiContext.empty().toMap());
        this.store.save(snapshot);
        this.emitter.start(SESSION_ID);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    // ── 混合批次：合法调用 park ─────────────────────────────────────────────

    static Stream<Arguments> parkCases() {
        return Stream.of(
                Arguments.of("rejected-first", List.of(Call.rejectedExcel("r-1"), Call.legalExcel("l-1"))),
                Arguments.of("rejected-middle",
                        List.of(Call.legalExcel("l-1"), Call.rejectedExcel("r-1"), Call.legalExcel("l-2"))),
                Arguments.of("rejected-last", List.of(Call.legalExcel("l-1"), Call.rejectedExcel("r-1"))),
                Arguments.of("two-rejected-around-legal",
                        List.of(Call.rejectedExcel("r-1"), Call.legalExcel("l-1"), Call.rejectedExcel("r-2"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parkCases")
    void parkedMixedBatchEagerlyEmitsOnlyRequiredRejectedFramesAndKeepsOriginalSegmentOrder(
            String scenario, List<Call> calls) {
        configure(true);
        seedBackendLedgers(calls);

        assertThatThrownBy(() -> execute(calls))
                .as("park 批在首个合法待决调用处交还控制流")
                .isInstanceOf(RunParkedException.class);

        assertMixedFrames(calls, true);
        assertTranscriptSegments(calls);
        assertRejectedPendingSettled(calls);
    }

    // ── 混合批次：全部合法调用即时返回 ─────────────────────────────────────

    static Stream<Arguments> instantCases() {
        List<Arguments> cases = new ArrayList<>();
        for (boolean publishAhead : List.of(true, false)) {
            String mode = publishAhead ? "publishAhead" : "blocking";
            cases.add(Arguments.of(mode + "-rejected-first", publishAhead,
                    List.of(Call.rejectedExcel("r-1"), Call.legalExcel("l-1"))));
            cases.add(Arguments.of(mode + "-rejected-middle", publishAhead,
                    List.of(Call.legalExcel("l-1"), Call.rejectedExcel("r-1"), Call.legalExcel("l-2"))));
            cases.add(Arguments.of(mode + "-rejected-last", publishAhead,
                    List.of(Call.legalExcel("l-1"), Call.rejectedExcel("r-1"))));
            cases.add(Arguments.of(mode + "-two-rejected-around-legal", publishAhead,
                    List.of(Call.rejectedExcel("r-1"), Call.legalExcel("l-1"), Call.rejectedExcel("r-2"))));
            cases.add(Arguments.of(mode + "-legal-backend-immediate", publishAhead,
                    List.of(Call.legalBackend("b-1"), Call.rejectedExcel("r-1"), Call.legalBackend("b-2"))));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("instantCases")
    void allImmediateLegalReturnsKeepRejectedFramesTranscriptOrderAndModelResponseOrder(
            String scenario, boolean publishAhead, List<Call> calls) {
        configure(publishAhead);
        autoResolveLegalFrontendCalls(calls);
        seedBackendLedgers(calls);

        ToolExecutionResult result = execute(calls);

        assertMixedFrames(calls, false);
        assertTranscriptSegments(calls);
        assertModelResponseOrder(result, calls);
    }

    // ── 单工具 / 全部拒绝 ─────────────────────────────────────────────────

    @Test
    void singleRejectedToolUsesExistingRejectionBranchWithoutSuspendedFrame() {
        configure(false);
        List<Call> calls = List.of(Call.rejectedExcel("r-only"));

        ToolExecutionResult result = execute(calls);

        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("suspended", "frontend_tool_request");
        assertThat(countFrame("tool_start", "r-only")).isEqualTo(1);
        assertThat(countFrame("frontend_tool_result", "r-only")).isEqualTo(1);
        assertTranscriptSegments(calls);
        assertModelResponseOrder(result, calls);
    }

    static Stream<Arguments> allRejectedCases() {
        return Stream.of(
                Arguments.of("single-rejected", false, List.of(Call.rejectedExcel("r-1"))),
                Arguments.of("two-rejected", false, List.of(Call.rejectedExcel("r-1"), Call.rejectedExcel("r-2"))),
                Arguments.of("three-rejected-park-enabled", true,
                        List.of(Call.rejectedExcel("r-1"), Call.rejectedExcel("r-2"), Call.rejectedExcel("r-3"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allRejectedCases")
    void allRejectedBatchKeepsExistingRejectionBranchAndOriginalOrder(String scenario, boolean publishAhead,
                                                                      List<Call> calls) {
        configure(publishAhead);

        ToolExecutionResult result = execute(calls);

        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("suspended", "frontend_tool_request");
        assertMixedFrames(calls, false);
        assertTranscriptSegments(calls);
        assertModelResponseOrder(result, calls);
    }

    @Test
    void singleLegalFrontendToolStillParksWithOnlyItsOwnCardFrames() {
        configure(true);
        List<Call> calls = List.of(Call.legalExcel("l-only"));

        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);

        assertMixedFrames(calls, true);
        assertThat(suspendedFrameToolCallIds()).containsExactly("l-only");
    }

    @Test
    void systemRejectedNonRequiredCallEmitsNoUserFrames() {
        configure(true);
        List<Call> calls = List.of(Call.rejectedForm("f-1"));

        ToolExecutionResult result = execute(calls);

        assertThat(this.store.archivedTypes(RUN_ID))
                .doesNotContain("suspended", "tool_start", "frontend_tool_result", "frontend_tool_request");
        assertModelResponseOrder(result, calls);
    }

    @Test
    void duplicateModelToolCallIdsAreRejectedBeforeFramesPendingOrMergedResponses() {
        configure(true);
        List<Call> calls = List.of(Call.rejectedExcel("dup-1"), Call.legalExcel("dup-1"));

        ToolExecutionResult result = execute(calls);

        assertThat(this.store.archivedTypes(RUN_ID))
                .doesNotContain("suspended", "tool_start", "tool_result", "frontend_tool_result",
                        "frontend_tool_request", "confirm_request");
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.appendCalls.get()).isZero();
        assertThat(this.persisted).isEmpty();
        assertThat(result.conversationHistory()).noneMatch(AssistantMessage.class::isInstance)
                .noneMatch(ToolResponseMessage.class::isInstance);
        Message failure = result.conversationHistory().getLast();
        assertThat(failure).isInstanceOf(UserMessage.class);
        assertThat(failure.getText()).contains("ILLEGAL_ARGUMENT").contains("toolCallId").contains("重复");
    }

    // ── resume：真实 manager + 归档帧，连续两次 + emitter 重建 ─────────────

    @Test
    void resumeTwiceKeepsRejectedFramesTranscriptSegmentsAndModelResponseOrderStable() {
        configure(true);
        List<Call> calls = List.of(Call.rejectedExcel("r-1"), Call.legalExcel("l-1"), Call.rejectedExcel("r-2"));
        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);

        assertMixedFrames(calls, true);
        assertTranscriptSegments(calls);
        Map<String, TranscriptEntry> afterPark = new LinkedHashMap<>(this.persisted);
        int framesAfterPark = this.store.events(RUN_ID).size();

        ConfirmGate.Submission decision = this.gate.submitFrontendResult(RUN_ID, "l-1", "{\"ok\":true}",
                "resume-test", false, ToolOutcome.OK.wire(), null);
        assertThat(decision.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(countFrame("frontend_tool_result", "l-1")).isEqualTo(1);

        ResumeFixture resume = resumeFixture();
        ResumeService.ResumeResult first = resume.service().resume(RUN_ID);

        assertThat(first.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertModelResponseOrderCaptured(resume.history(), calls);
        assertMixedFrames(calls, false);
        assertTranscriptSegments(calls);
        assertRejectedFrameCounts(calls, 1);
        assertPersistedStable(afterPark);
        assertThat(this.store.events(RUN_ID).size()).isGreaterThan(framesAfterPark);

        Map<String, TranscriptEntry> afterFirst = new LinkedHashMap<>(this.persisted);
        int framesAfterFirst = this.store.events(RUN_ID).size();
        int resumeDrivesAfterFirst = resume.drives().get();

        ResumeService.ResumeResult second = resume.service().resume(RUN_ID);

        assertThat(second.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertThat(resume.drives().get()).isEqualTo(resumeDrivesAfterFirst);
        assertThat(this.store.events(RUN_ID)).hasSize(framesAfterFirst);
        assertPersistedStable(afterFirst);
        assertMixedFrames(calls, false);
        assertTranscriptSegments(calls);
        assertRejectedFrameCounts(calls, 1);

        assertRecreatedEmitterReadsSameCanonicalOrder(calls);
        assertTerminalRecoveryReadsSameArchive(calls);
    }

    // ── 跨任务 mismatch：仅放行已结算 mismatch，其余静默项仍排除 ─────────

    @Test
    void parkedMismatchSettlementRewritesSameEntryIdTerminalAndKeepsMixedBatchVisibleCalls() {
        configure(true);
        List<Call> calls = List.of(Call.rejectedExcel("r-1"), Call.rejectedForm("f-1"), Call.legalExcel("l-1"));
        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);

        List<String> parkKeys = List.copyOf(this.persisted.keySet());
        TranscriptEntry parkAssistant = assistantWithTools(this.persisted);
        assertThat(parkAssistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("r-1", "l-1");
        Map<?, ?> parkMismatchState = (Map<?, ?>) parkAssistant.toolCallStates().get("l-1");
        assertThat(parkMismatchState.get("status")).isEqualTo(PendingToolCall.PENDING);
        assertThat(parkMismatchState.get("userTextCode")).isEqualTo("TOOL_RESULT_UNCERTAIN");
        Map<?, ?> parkRejectedState = (Map<?, ?>) parkAssistant.toolCallStates().get("r-1");
        Object parkRejectedCode = parkRejectedState.get("code");
        TranscriptEntry parkMismatchTool = this.persisted.get(TranscriptEntries.toolEntryId(RUN_ID, "l-1"));
        assertThat(parkMismatchTool).isNotNull();
        assertThat(parkMismatchTool.code()).isNull();

        ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, "l-1",
                PendingToolCall.KIND_FRONTEND, 42L, 7L);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(RUN_ID, "l-1").getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(this.store.pending(RUN_ID, "l-1").getCode()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(this.store.pending(RUN_ID, "l-1").isTranscriptSegmentRequired()).isFalse();

        ResumeFixture resume = resumeFixture();
        ResumeService.ResumeResult result = resume.service().resume(RUN_ID);
        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);

        assertThat(this.persisted.keySet()).containsExactlyElementsOf(parkKeys);
        assertThat(this.persisted).doesNotContainKey(TranscriptEntries.toolEntryId(RUN_ID, "f-1"));
        TranscriptEntry assistant = assistantWithTools(this.persisted);
        assertThat(assistant.entryId()).isEqualTo(parkAssistant.entryId());
        assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("r-1", "l-1");
        assertThat(assistant.toolCallStates()).doesNotContainKey("f-1");
        Map<?, ?> mismatchState = (Map<?, ?>) assistant.toolCallStates().get("l-1");
        assertThat(mismatchState.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(mismatchState.get("outcome")).isEqualTo(ToolOutcome.REJECTED.wire());
        assertThat(mismatchState.get("code")).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(mismatchState.get("transcriptSegmentRequired")).isEqualTo(false);
        assertThat(mismatchState.get("decision")).isEqualTo("rejected");
        assertThat(mismatchState.get("userTextCode")).isNotEqualTo("TOOL_RESULT_UNCERTAIN");
        Map<?, ?> rejectedState = (Map<?, ?>) assistant.toolCallStates().get("r-1");
        assertThat(rejectedState.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(rejectedState.get("code")).isEqualTo(parkRejectedCode);
        assertThat(rejectedState.get("code")).isNotEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        TranscriptEntry mismatchTool = this.persisted.get(TranscriptEntries.toolEntryId(RUN_ID, "l-1"));
        assertThat(mismatchTool).isNotNull();
        assertThat(mismatchTool.status()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(mismatchTool.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
        assertThat(mismatchTool.code()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(mismatchTool.result()).isEqualTo(this.store.pending(RUN_ID, "l-1").getResultText());
        assertThat(mismatchTool.result()).doesNotContain("返回原任务", "原任务未");
        TranscriptEntry rejectedTool = this.persisted.get(TranscriptEntries.toolEntryId(RUN_ID, "r-1"));
        assertThat(rejectedTool).isNotNull();
        assertThat(rejectedTool.code()).isNull();
        assertThat(rejectedTool.code()).isNotEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(assistant.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactly("r-1", "l-1");
        assertModelResponseOrderCaptured(resume.history(), calls);
        assertThat(this.store.events(RUN_ID)).noneMatch(frame -> "error".equals(frame.get("type"))
                && ErrorCodes.AI_TRANSCRIPT_INCOMPLETE.equals(frame.get("code")));
        assertRejectedFrameCounts(calls, 1);
    }

    @Test
    void mismatchSettledTranscriptRewriteIsIdempotentAndCoversOldPendingInPlace() {
        configure(true);
        List<Call> calls = List.of(Call.legalExcel("l-1"));
        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);
        ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, "l-1",
                PendingToolCall.KIND_FRONTEND, 42L, 7L);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        List<String> parkKeys = List.copyOf(this.persisted.keySet());
        PendingToolCall settled = this.store.pending(RUN_ID, "l-1");
        AssistantMessage assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("l-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":10}")))
                .build();

        String assistantEntryId = TranscriptEntries.assistantEntryId(RUN_ID, List.of(
                new TranscriptEntry.ToolCallView("l-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":10}")));
        this.manager.refreshSettledBatchTranscript(RUN_ID, assistant, List.of(settled));
        assertThat(this.persisted.keySet()).containsExactlyElementsOf(parkKeys);
        TranscriptEntry first = this.persisted.get(assistantEntryId);
        Map<?, ?> firstState = (Map<?, ?>) first.toolCallStates().get("l-1");
        assertThat(firstState.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(firstState.get("outcome")).isEqualTo(ToolOutcome.REJECTED.wire());
        assertThat(firstState.get("code")).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(firstState.get("transcriptSegmentRequired")).isEqualTo(false);
        assertThat(firstState.get("userTextCode")).isNotEqualTo("TOOL_RESULT_UNCERTAIN");
        int appendAfterFirst = this.appendCalls.get();

        this.manager.refreshSettledBatchTranscript(RUN_ID, assistant, List.of(settled));
        assertThat(this.appendCalls.get()).isEqualTo(appendAfterFirst + 1);
        assertThat(this.persisted.keySet()).containsExactlyElementsOf(parkKeys);
        TranscriptEntry second = this.persisted.get(assistantEntryId);
        Map<?, ?> secondState = (Map<?, ?>) second.toolCallStates().get("l-1");
        assertThat(secondState.get("status")).isEqualTo(firstState.get("status"));
        assertThat(secondState.get("outcome")).isEqualTo(firstState.get("outcome"));
        assertThat(secondState.get("code")).isEqualTo(firstState.get("code"));
        assertThat(secondState.get("transcriptSegmentRequired"))
                .isEqualTo(firstState.get("transcriptSegmentRequired"));
        assertThat(secondState.get("userTextCode")).isEqualTo(firstState.get("userTextCode"));
        assertThat(this.persisted.get(TranscriptEntries.toolEntryId(RUN_ID, "l-1")).status())
                .isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
    }

    @Test
    void onlySettledMismatchIsExemptFromTranscriptSegmentRequiredFilter() {
        configure(false);
        PendingToolCall silentSchema = settledSilentPending("f-schema", "generative_form",
                ErrorCodes.FORM_SCHEMA_REJECTED);
        PendingToolCall silentSlots = settledSilentPending("f-slots", "generative_form",
                ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
        this.store.putPending(RUN_ID, silentSchema);
        this.store.putPending(RUN_ID, silentSlots);
        AssistantMessage silentAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("f-schema", "function", "generative_form", "{}"),
                        new AssistantMessage.ToolCall("f-slots", "function", "generative_form", "{}")))
                .build();
        int before = this.appendCalls.get();

        this.manager.refreshSettledBatchTranscript(RUN_ID, silentAssistant,
                List.of(silentSchema, silentSlots));

        assertThat(this.appendCalls.get()).isEqualTo(before);
        assertThat(this.persisted).isEmpty();

        PendingToolCall mismatch = settledSilentPending("f-mismatch", "generative_form", ErrorCodes.TASK_CONTEXT_MISMATCH);
        this.store.putPending(RUN_ID, mismatch);
        AssistantMessage mixedAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("f-mismatch", "function", "generative_form", "{}"),
                        new AssistantMessage.ToolCall("f-schema", "function", "generative_form", "{}"),
                        new AssistantMessage.ToolCall("f-slots", "function", "generative_form", "{}")))
                .build();

        this.manager.refreshSettledBatchTranscript(RUN_ID, mixedAssistant, List.of(mismatch, silentSchema, silentSlots));

        assertThat(this.appendCalls.get()).isEqualTo(before + 1);
        TranscriptEntry assistant = assistantWithTools(this.persisted);
        assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly("f-mismatch");
        assertThat(assistant.toolCallStates()).containsOnlyKeys("f-mismatch");
        Map<?, ?> state = (Map<?, ?>) assistant.toolCallStates().get("f-mismatch");
        assertThat(state.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(state.get("code")).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(state.get("transcriptSegmentRequired")).isEqualTo(false);
        assertThat(this.persisted).doesNotContainKeys(
                TranscriptEntries.toolEntryId(RUN_ID, "f-schema"),
                TranscriptEntries.toolEntryId(RUN_ID, "f-slots"));
    }

    @Test
    void mismatchFirstMixedBatchKeepsMismatchEntryIdThroughParkRewritePendingRetentionAndTerminal() {
        configure(true);
        List<Call> calls = List.of(Call.legalExcel("m-1"), Call.rejectedExcel("o-1"),
                Call.rejectedForm("s-1"), Call.legalExcel("p-1"));
        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);

        List<String> parkKeys = List.copyOf(this.persisted.keySet());
        String mismatchEntryId = TranscriptEntries.assistantEntryId(RUN_ID, List.of(
                new TranscriptEntry.ToolCallView("m-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":10}"),
                new TranscriptEntry.ToolCallView("o-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":21}"),
                new TranscriptEntry.ToolCallView("p-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":10}")));
        TranscriptEntry parkAssistant = assistantWithTools(this.persisted);
        assertThat(parkAssistant.entryId()).isEqualTo(mismatchEntryId);
        assertThat(parkAssistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("m-1", "o-1", "p-1");
        assertThat(parkAssistant.toolCallStates()).containsOnlyKeys("m-1", "o-1", "p-1");
        assertThat(((Map<?, ?>) parkAssistant.toolCallStates().get("m-1")).get("status"))
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.persisted).doesNotContainKey(TranscriptEntries.assistantEntryId(RUN_ID, List.of(
                new TranscriptEntry.ToolCallView("o-1", "function", "excel_state", "{}"))));

        ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, "m-1",
                PendingToolCall.KIND_FRONTEND, 42L, 7L);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        // ResumeService 对其余外部 PENDING 返回 PENDING_UNRESOLVED；以下直接调用其 finally 同一写点，
        // 验证 mismatch 已结算时普通待决项仍被保留在同一 mismatch 命名的 assistant 条目中。
        List<PendingToolCall> batch = List.copyOf(this.store.get(RUN_ID).getInFlightToolCalls());
        AssistantMessage batchAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("m-1", "function", "excel_state",
                                "{\"action\":\"read\",\"maxRows\":10}"),
                        new AssistantMessage.ToolCall("o-1", "function", "excel_state",
                                "{\"action\":\"read\",\"maxRows\":21}"),
                        new AssistantMessage.ToolCall("s-1", "function", "generative_form",
                                "{\"form\":{\"bad\":true}}"),
                        new AssistantMessage.ToolCall("p-1", "function", "excel_state",
                                "{\"action\":\"read\",\"maxRows\":10}")))
                .build();
        this.manager.refreshSettledBatchTranscript(RUN_ID, batchAssistant, batch);

        assertThat(this.persisted.keySet()).containsExactlyElementsOf(parkKeys);
        TranscriptEntry retainedAssistant = assistantWithTools(this.persisted);
        assertThat(retainedAssistant.entryId()).isEqualTo(mismatchEntryId);
        assertThat(retainedAssistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("m-1", "o-1", "p-1");
        assertThat(retainedAssistant.toolCallStates()).doesNotContainKey("s-1");
        Map<?, ?> mismatchState = (Map<?, ?>) retainedAssistant.toolCallStates().get("m-1");
        assertThat(mismatchState.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(mismatchState.get("outcome")).isEqualTo(ToolOutcome.REJECTED.wire());
        assertThat(mismatchState.get("code")).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
        assertThat(mismatchState.get("transcriptSegmentRequired")).isEqualTo(false);
        assertThat(mismatchState.get("userTextCode")).isNotEqualTo("TOOL_RESULT_UNCERTAIN");
        assertThat(retainedAssistant.toolCallStates().get("o-1")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) retainedAssistant.toolCallStates().get("o-1")).get("status"))
                .isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
        assertThat(((Map<?, ?>) retainedAssistant.toolCallStates().get("p-1")).get("status"))
                .isEqualTo(PendingToolCall.PENDING);

        ConfirmGate.Submission pendingSettled = this.gate.submitFrontendResult(RUN_ID, "p-1",
                "{\"ok\":true}", "r3-test", false, ToolOutcome.OK.wire(), null);
        assertThat(pendingSettled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        ResumeFixture resume = resumeFixture();
        ResumeService.ResumeResult resumed = resume.service().resume(RUN_ID);
        assertThat(resumed.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(this.persisted.keySet()).containsExactlyElementsOf(parkKeys);
        TranscriptEntry afterResume = assistantWithTools(this.persisted);
        assertThat(afterResume.entryId()).isEqualTo(mismatchEntryId);
        assertThat(afterResume.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("m-1", "o-1", "p-1");
        assertThat(this.persisted).doesNotContainKey(TranscriptEntries.assistantEntryId(RUN_ID, List.of(
                new TranscriptEntry.ToolCallView("o-1", "function", "excel_state", "{}"))));

        PendingToolCall m = this.store.pending(RUN_ID, "m-1");
        PendingToolCall o = this.store.pending(RUN_ID, "o-1");
        PendingToolCall s = this.store.pending(RUN_ID, "s-1");
        PendingToolCall p = this.store.pending(RUN_ID, "p-1");
        Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
        pendings.put("m-1", m);
        pendings.put("o-1", o);
        pendings.put("s-1", s);
        pendings.put("p-1", p);
        Map<String, String> statuses = new LinkedHashMap<>();
        for (Map.Entry<String, PendingToolCall> item : pendings.entrySet()) {
            statuses.put(item.getKey(), item.getValue().getStatus());
        }
        ToolResponseMessage toolMessage = ToolResponseMessage.builder()
                .responses(List.of(
                        new ToolResponseMessage.ToolResponse("m-1", "excel_state", m.getResultText()),
                        new ToolResponseMessage.ToolResponse("o-1", "excel_state", "o-result"),
                        new ToolResponseMessage.ToolResponse("s-1", "generative_form", "silent"),
                        new ToolResponseMessage.ToolResponse("p-1", "excel_state", "p-result")))
                .build();
        AssistantMessage finalAssistant = AssistantMessage.builder().content("最终回答").build();
        List<TranscriptEntry> terminalEntries = TranscriptEntries.fromRunTerminal(
                List.of(batchAssistant, toolMessage, finalAssistant), pendings, RUN_ID, 1L, true, statuses,
                id -> false);
        TranscriptEntry terminalToolAssistant = terminalEntries.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && entry.toolCalls() != null)
                .findFirst().orElseThrow();
        assertThat(terminalToolAssistant.entryId()).isEqualTo(mismatchEntryId);
        assertThat(terminalToolAssistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("o-1", "p-1");
        assertThat(terminalEntries).extracting(TranscriptEntry::entryId)
                .noneMatch(id -> id.contains("assistant:o-1") || id.contains("assistant:p-1") || id.contains("s-1"));
        assertThat(terminalEntries).filteredOn(entry -> "tool".equals(entry.kind()))
                .extracting(TranscriptEntry::toolCallId).containsExactly("o-1", "p-1");
        assertThat(terminalEntries).filteredOn(entry -> "assistant".equals(entry.kind())
                        && (entry.toolCalls() == null || entry.toolCalls().isEmpty()))
                .extracting(TranscriptEntry::text).contains("最终回答");
        assertModelResponseOrderCaptured(resume.history(), calls);
        assertThat(this.store.events(RUN_ID)).noneMatch(frame -> "error".equals(frame.get("type"))
                && ErrorCodes.AI_TRANSCRIPT_INCOMPLETE.equals(frame.get("code")));
    }

    @Test
    void silentFirstMixedBatchKeepsOrdinaryEntryIdThroughParkRewriteResumeAndTerminal() {
        configure(true);
        List<Call> calls = List.of(Call.rejectedForm("s-1"), Call.legalExcel("o-1"));
        assertThatThrownBy(() -> execute(calls)).isInstanceOf(RunParkedException.class);

        String ordinaryEntryId = TranscriptEntries.assistantEntryId(RUN_ID, List.of(
                new TranscriptEntry.ToolCallView("o-1", "function", "excel_state",
                        "{\"action\":\"read\",\"maxRows\":10}")));
        TranscriptEntry parkAssistant = assistantWithTools(this.persisted);
        assertThat(parkAssistant.entryId()).isEqualTo(ordinaryEntryId);
        assertThat(parkAssistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("o-1");
        assertThat(this.persisted.keySet()).noneMatch(id -> id.contains("s-1"));

        ConfirmGate.Submission settled = this.gate.submitFrontendResult(RUN_ID, "o-1", "{\"ok\":true}",
                "r3-test", false, ToolOutcome.OK.wire(), null);
        assertThat(settled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        ResumeFixture resume = resumeFixture();
        assertThat(resume.service().resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        TranscriptEntry afterResume = assistantWithTools(this.persisted);
        assertThat(afterResume.entryId()).isEqualTo(ordinaryEntryId);
        assertThat(afterResume.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("o-1");
        assertThat(this.persisted.keySet()).noneMatch(id -> id.contains("s-1"));

        PendingToolCall silent = this.store.pending(RUN_ID, "s-1");
        PendingToolCall ordinary = this.store.pending(RUN_ID, "o-1");
        Map<String, PendingToolCall> pendings = new LinkedHashMap<>();
        pendings.put("s-1", silent);
        pendings.put("o-1", ordinary);
        Map<String, String> statuses = Map.of("s-1", silent.getStatus(), "o-1", ordinary.getStatus());
        AssistantMessage assistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("s-1", "function", "generative_form",
                                "{\"form\":{\"bad\":true}}"),
                        new AssistantMessage.ToolCall("o-1", "function", "excel_state",
                                "{\"action\":\"read\",\"maxRows\":10}")))
                .build();
        ToolResponseMessage toolMessage = ToolResponseMessage.builder()
                .responses(List.of(
                        new ToolResponseMessage.ToolResponse("s-1", "generative_form", "silent"),
                        new ToolResponseMessage.ToolResponse("o-1", "excel_state", "o-result")))
                .build();
        List<TranscriptEntry> terminalEntries = TranscriptEntries.fromRunTerminal(List.of(assistant, toolMessage),
                pendings, RUN_ID, 1L, false, statuses, id -> false);
        assertThat(terminalEntries).isNotEmpty();
        assertThat(terminalEntries.getFirst().entryId()).isEqualTo(ordinaryEntryId);
        assertThat(terminalEntries.getFirst().toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactly("o-1");
        assertThat(terminalEntries).extracting(TranscriptEntry::entryId).noneMatch(id -> id.contains("s-1"));
        assertThat(terminalEntries).filteredOn(entry -> "tool".equals(entry.kind()))
                .extracting(TranscriptEntry::toolCallId).containsExactly("o-1");
    }

    private PendingToolCall settledSilentPending(String toolCallId, String name, String code) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(name);
        pending.setType("function");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{}");
        pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
        pending.setOutcome(ToolOutcome.REJECTED.wire());
        pending.setCode(code);
        pending.setReason(code);
        pending.setResultText("system rejected: " + code);
        pending.setTranscriptSegmentRequired(false);
        pending.setExecuted(false);
        pending.setResolvedAtMs(System.currentTimeMillis());
        return pending;
    }

    // ── 断言辅助 ──────────────────────────────────────────────────────────

    private void assertMixedFrames(List<Call> calls, boolean parked) {
        List<Map<String, Object>> events = this.store.events(RUN_ID);
        List<Call> legal = calls.stream().filter(call -> !call.rejected()).toList();
        if (!legal.isEmpty()) {
            assertThat(events.stream().filter(frame -> "suspended".equals(frame.get("type")))).hasSize(1);
            assertThat(suspendedFrameToolCallIds()).containsExactlyElementsOf(legal.stream().map(Call::id).toList());
            int suspendedIndex = indexOf(events, "suspended", null);
            int firstStart = indexOf(events, "tool_start", null);
            assertThat(firstStart).isGreaterThan(suspendedIndex);
            int firstRequest = indexOf(events, "frontend_tool_request", null);
            if (firstRequest >= 0) {
                assertThat(firstStart).isLessThan(firstRequest);
            }
        } else {
            assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("suspended");
        }
        for (Call call : calls) {
            if (call.rejected()) {
                if (call.requiresSegment()) {
                    assertThat(countFrame("tool_start", call.id())).isEqualTo(1);
                    assertThat(countFrame("frontend_tool_result", call.id())).isEqualTo(1);
                    assertThat(countFrame("frontend_tool_request", call.id())).isZero();
                    int firstRequest = indexOf(events, "frontend_tool_request", null);
                    if (firstRequest >= 0) {
                        assertThat(indexOf(events, "tool_start", call.id())).isLessThan(firstRequest);
                        assertThat(indexOf(events, "frontend_tool_result", call.id())).isLessThan(firstRequest);
                    }
                } else {
                    assertThat(countFrame("tool_start", call.id())).isZero();
                    assertThat(countFrame("frontend_tool_result", call.id())).isZero();
                    assertThat(countFrame("frontend_tool_request", call.id())).isZero();
                }
                continue;
            }
            assertThat(countFrame("tool_start", call.id())).isEqualTo(1);
            if ("excel_state".equals(call.name())) {
                assertThat(countFrame("frontend_tool_request", call.id())).isEqualTo(1);
                assertThat(countFrame("frontend_tool_result", call.id())).isEqualTo(parked ? 0 : 1);
            } else {
                assertThat(countFrame("frontend_tool_request", call.id())).isZero();
                assertThat(countFrame("frontend_tool_result", call.id())).isZero();
                assertThat(countFrame("tool_result", call.id())).isEqualTo(1);
            }
        }
    }

    private void assertTranscriptSegments(List<Call> calls) {
        List<TranscriptEntry> assistants = this.persisted.values().stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .toList();
        assertThat(assistants).as("本批 assistant 展示条目").hasSize(1);
        TranscriptEntry assistant = assistants.getFirst();
        List<String> requiredIds = calls.stream().filter(Call::requiresSegment).map(Call::id).toList();
        assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                .containsExactlyElementsOf(requiredIds);
        assertThat(assistant.segments()).isNotNull();
        assertThat(assistant.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactlyElementsOf(requiredIds);
    }

    private void assertModelResponseOrder(ToolExecutionResult result, List<Call> calls) {
        assertThat(toolResponseIds(result.conversationHistory()))
                .containsExactlyElementsOf(calls.stream().map(Call::id).toList());
    }

    private void assertModelResponseOrderCaptured(List<Message> history, List<Call> calls) {
        assertThat(toolResponseIds(history))
                .containsExactlyElementsOf(calls.stream().map(Call::id).toList());
    }

    private static List<String> toolResponseIds(List<Message> history) {
        return history.stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .map(ToolResponseMessage.ToolResponse::id)
                .toList();
    }

    private void assertRejectedPendingSettled(List<Call> calls) {
        for (Call call : calls) {
            if (call.rejected() && call.requiresSegment()) {
                assertThat(this.store.pending(RUN_ID, call.id()).getStatus())
                        .isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
                assertThat(this.store.pending(RUN_ID, call.id()).getCode()).isEqualTo(EXCEL_REJECT_CODE);
            }
        }
    }

    private void assertRejectedFrameCounts(List<Call> calls, int expected) {
        for (Call call : calls) {
            if (call.rejected() && call.requiresSegment()) {
                assertThat(countFrame("tool_start", call.id())).isEqualTo(expected);
                assertThat(countFrame("frontend_tool_result", call.id())).isEqualTo(expected);
                assertThat(countFrame("frontend_tool_request", call.id())).isZero();
            }
        }
    }

    private void assertPersistedStable(Map<String, TranscriptEntry> before) {
        assertThat(this.persisted.keySet()).containsExactlyElementsOf(before.keySet());
        TranscriptEntry beforeAssistant = assistantWithTools(before);
        TranscriptEntry afterAssistant = assistantWithTools(this.persisted);
        assertThat(afterAssistant.segments()).containsExactlyElementsOf(beforeAssistant.segments());
        for (Map.Entry<String, TranscriptEntry> entry : before.entrySet()) {
            if ("tool".equals(entry.getValue().kind()) && "rejected".equals(entry.getValue().outcome())) {
                TranscriptEntry now = this.persisted.get(entry.getKey());
                assertThat(now.status()).isEqualTo(entry.getValue().status());
                assertThat(now.result()).isEqualTo(entry.getValue().result());
            }
        }
    }

    private static TranscriptEntry assistantWithTools(Map<String, TranscriptEntry> entries) {
        return entries.values().stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
    }

    private void assertRecreatedEmitterReadsSameCanonicalOrder(List<Call> calls) {
        TranscriptEntry persistedAssistant = assistantWithTools(this.persisted);
        SseChatEmitter recreated = new SseChatEmitter(RUN_ID, this.store, new StoreFrameStore(this.store),
                Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
                AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
        List<TranscriptEntry.ToolCallView> views = calls.stream()
                .map(call -> new TranscriptEntry.ToolCallView(call.id(), "function", call.name(), call.args()))
                .toList();
        List<TranscriptEntry.SegmentView> rebuilt = recreated.transcriptSegments(persistedAssistant.entryId(),
                views, persistedAssistant.text(), persistedAssistant.reasoning());
        assertThat(rebuilt).isNotNull();
        assertThat(rebuilt).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactlyElementsOf(calls.stream().map(Call::id).toList());
        assertThat(rebuilt.stream().filter(segment -> "tool".equals(segment.kind()))
                .map(TranscriptEntry.SegmentView::seq).toList())
                .containsExactlyElementsOf(persistedAssistant.segments().stream()
                        .filter(segment -> "tool".equals(segment.kind()))
                        .map(TranscriptEntry.SegmentView::seq).toList());
    }

    private void assertTerminalRecoveryReadsSameArchive(List<Call> calls) {
        this.emitter.isTextStarted();
        this.emitter.delta("最终答复");
        this.emitter.isTextEnded("最终答复".length());
        this.emitter.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = this.store.get(RUN_ID);
        List<Message> terminalHistory = new ArrayList<>(this.codec.deserializeAll(snapshot.getMessageJson()));
        terminalHistory.add(AssistantMessage.builder().content("最终答复").build());
        snapshot.setMessageJson(this.codec.serializeAll(terminalHistory));
        snapshot.setFinalText("最终答复");
        snapshot.setStatus(RunSnapshot.DONE);
        this.store.save(snapshot);
        ConversationTranscriptStore recoveryTranscript = mock(ConversationTranscriptStore.class);
        Map<String, TranscriptEntry> recoveredEntries = new LinkedHashMap<>();
        when(recoveryTranscript.isAppended(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(inv -> {
            List<TranscriptEntry> entries = inv.getArgument(3);
            for (TranscriptEntry entry : entries) {
                recoveredEntries.put(entry.entryId(), entry);
            }
            return true;
        });
        when(recoveryTranscript.isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(true);
        when(recoveryTranscript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenAnswer(inv ->
                new ConversationTranscriptStore.ReadPage(List.copyOf(recoveredEntries.values()),
                        recoveredEntries.size(), 1L, null, false, false));
        ResilientChatService terminalService = new ResilientChatService(mock(AiProviderRegistry.class),
                mock(ChatMemory.class), this.codec, this.store, registry(), this.toolRegistry,
                mock(ContextBuilder.class), mock(AiSessionService.class), this.properties, this.cancellations,
                this.beacon, mock(ScheduledExecutorService.class));
        ReflectionTestUtils.setField(terminalService, "transcript", recoveryTranscript);

        Object recovery = ReflectionTestUtils.invokeMethod(terminalService, "recoverTerminalTranscript", snapshot);

        assertThat(Boolean.TRUE.equals(ReflectionTestUtils.getField(recovery, "historyComplete"))).isTrue();
        TranscriptEntry recoveredAssistant = recoveredEntries.values().stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recoveredAssistant.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactlyElementsOf(calls.stream().map(Call::id).toList());
        assertRejectedFrameCounts(calls, 1);
    }

    private List<String> suspendedFrameToolCallIds() {
        Map<String, Object> suspended = this.store.events(RUN_ID).stream()
                .filter(frame -> "suspended".equals(frame.get("type")))
                .findFirst().orElseThrow();
        Object toolCalls = suspended.get("toolCalls");
        assertThat(toolCalls).isInstanceOf(List.class);
        List<String> ids = new ArrayList<>();
        for (Object item : (List<?>) toolCalls) {
            ids.add(String.valueOf(((Map<?, ?>) item).get("toolCallId")));
        }
        return ids;
    }

    private int countFrame(String type, String toolCallId) {
        return (int) this.store.events(RUN_ID).stream()
                .filter(frame -> type.equals(frame.get("type")))
                .filter(frame -> toolCallId.equals(frame.get("toolCallId")))
                .count();
    }

    private static int indexOf(List<Map<String, Object>> events, String type, String toolCallId) {
        for (int i = 0; i < events.size(); i++) {
            Map<String, Object> frame = events.get(i);
            if (!type.equals(frame.get("type"))) {
                continue;
            }
            if (toolCallId == null || toolCallId.equals(frame.get("toolCallId"))) {
                return i;
            }
        }
        return -1;
    }

    // ── 执行与夹具 ────────────────────────────────────────────────────────

    private void configure(boolean publishAhead) {
        this.properties.getPark().setEnabled(publishAhead);
    }

    private void autoResolveLegalFrontendCalls(List<Call> calls) {
        for (Call call : calls) {
            if (!call.rejected() && "excel_state".equals(call.name())) {
                this.emitter.autoResolve(call.id(), "{\"ok\":true,\"callId\":\"" + call.id() + "\"}");
            }
        }
    }

    private void seedBackendLedgers(List<Call> calls) {
        for (Call call : calls) {
            if ("list_tasks".equals(call.name())) {
                this.store.seedLedger(RUN_ID, call.id(), call.name(), "任务 " + call.id() + " 的结果");
            }
        }
    }

    private ToolExecutionResult execute(List<Call> calls) {
        List<AssistantMessage.ToolCall> toolCalls = calls.stream()
                .map(call -> new AssistantMessage.ToolCall(call.id(), "function", call.name(), call.args()))
                .toList();
        AssistantMessage assistant = AssistantMessage.builder().content("").toolCalls(toolCalls).build();
        ChatResponse response = new ChatResponse(List.of(new Generation(assistant)));
        Prompt prompt = new Prompt(List.of(new UserMessage("请执行批量前端工具")),
                ToolCallingChatOptions.builder().toolCallbacks(List.of())
                        .toolContext(Map.of("runId", RUN_ID, "sessionId", SESSION_ID)).build());
        return this.manager.executeToolCalls(prompt, response);
    }

    private ResumeFixture resumeFixture() {
        ResilientChatService chatService = mock(ResilientChatService.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        AtomicInteger drives = new AtomicInteger();
        List<List<Message>> captured = new ArrayList<>();
        when(chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
        when(chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenReturn(new Prompt(List.of(new UserMessage("继续"))));
        doAnswer(invocation -> {
            drives.incrementAndGet();
            @SuppressWarnings("unchecked")
            List<Message> history = invocation.getArgument(3);
            captured.add(new ArrayList<>(history));
            return null;
        }).when(chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any(SseChatEmitter.class));
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        ResumeService service = new ResumeService(this.store, registry(), this.codec, chatService, this.manager,
                executor, this.properties, this.cancellations, new ToolResultLimiter(this.properties));
        return new ResumeFixture(service, drives, new CapturedHistory(captured));
    }

    private RunRegistry registry() {
        return new RunRegistry(this.store, this.properties, this.frames, null, null, null) {
            @Override
            public SseChatEmitter of(String runId) {
                return SpToolCallingManagerMixedFrontendTranscriptTest.this.emitter;
            }

            @Override
            public SseChatEmitter find(String runId) {
                return SpToolCallingManagerMixedFrontendTranscriptTest.this.emitter;
            }
        };
    }

    private static FrontendToolGuard excelStateGuard() {
        return new FrontendToolGuard() {

            @Override
            public boolean canSupport(String toolName) {
                return "excel_state".equals(toolName);
            }

            @Override
            public Verdict inspectArguments(String argumentsJson) {
                return inspect(argumentsJson);
            }

            @Override
            public Verdict inspectArguments(String toolName, String argumentsJson) {
                return inspect(argumentsJson);
            }

            @Override
            public Verdict inspectResult(String argumentsJson, String resultJson) {
                return Verdict.accept();
            }

            private Verdict inspect(String argumentsJson) {
                return argumentsJson != null && argumentsJson.contains(REJECT_MARKER)
                        ? Verdict.reject(EXCEL_REJECT_CODE, "表格参数不合法", List.of("maxRows 超出上限"))
                        : Verdict.accept();
            }
        };
    }

    private static FrontendToolGuard generativeFormGuard() {
        return new FrontendToolGuard() {

            @Override
            public boolean canSupport(String toolName) {
                return "generative_form".equals(toolName);
            }

            @Override
            public Verdict inspectArguments(String argumentsJson) {
                return reject();
            }

            @Override
            public Verdict inspectArguments(String toolName, String argumentsJson) {
                return reject();
            }

            @Override
            public Verdict inspectResult(String argumentsJson, String resultJson) {
                return Verdict.accept();
            }

            private Verdict reject() {
                return Verdict.reject(ErrorCodes.FORM_SCHEMA_REJECTED, "表单 schema 未通过白名单校验",
                        List.of("fields 不合法"));
            }
        };
    }

    private record Call(String id, String name, String args, boolean rejected, boolean requiresSegment) {

        static Call legalExcel(String id) {
            return new Call(id, "excel_state", "{\"action\":\"read\",\"maxRows\":10}", false, true);
        }

        static Call rejectedExcel(String id) {
            return new Call(id, "excel_state", "{\"action\":\"read\",\"maxRows\":21}", true, true);
        }

        static Call legalBackend(String id) {
            return new Call(id, "list_tasks", "{\"page\":0}", false, true);
        }

        static Call rejectedForm(String id) {
            return new Call(id, "generative_form", "{\"form\":{\"bad\":true}}", true, false);
        }
    }

    private record ResumeFixture(ResumeService service, AtomicInteger drives, CapturedHistory captured) {

        List<Message> history() {
            return this.captured.histories().isEmpty() ? List.of() : this.captured.histories().getFirst();
        }
    }

    private record CapturedHistory(List<List<Message>> histories) {
    }

    /**
     * 出帧替身在 await 建立闸门之后立刻模拟"前端即时回填"，覆盖全部合法调用即时返回的批。
     */
    private static final class AutoResolveEmitter extends SseChatEmitter {

        private final Map<String, String> autoResolve = new LinkedHashMap<>();

        private ConfirmGate boundGate;

        private AutoResolveEmitter(String runId, InMemoryRunStore store, FrameStore frames, AiProperties properties) {
            super(runId, store, frames, Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
                    AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
        }

        private void bindGate(ConfirmGate gate) {
            this.boundGate = gate;
        }

        private void autoResolve(String toolCallId, String payload) {
            this.autoResolve.put(toolCallId, payload);
        }

        @Override
        public int completeSubscriptions() {
            int count = super.completeSubscriptions();
            resolveNext();
            return count;
        }

        private void resolveNext() {
            if (this.boundGate == null || this.autoResolve.isEmpty()) {
                return;
            }
            Iterator<Map.Entry<String, String>> iterator = this.autoResolve.entrySet().iterator();
            Map.Entry<String, String> next = iterator.next();
            iterator.remove();
            this.boundGate.submitFrontendResult(RUN_ID, next.getKey(), next.getValue(), "test-auto", false,
                    ToolOutcome.OK.wire(), null);
        }
    }

    private static final class StoreFrameStore implements FrameStore {

        private final InMemoryRunStore store;

        private final AtomicLong localSeqs = new AtomicLong();

        private StoreFrameStore(InMemoryRunStore store) {
            this.store = store;
        }

        @Override
        public long nextSeq(String runId) {
            long local = this.localSeqs.incrementAndGet();
            long persisted = Math.max(this.store.lastIssuedSeq(runId), this.store.lastEventSeq(runId));
            long next = Math.max(local, persisted + 1L);
            this.store.recordIssuedSeq(runId, next);
            return next;
        }

        @Override
        public void append(String runId, Map<String, Object> frame) {
            this.store.appendEvent(runId, frame);
        }

        @Override
        public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame,
                                                 PayloadFactory payloadFactory, long expectedEpoch) {
            long seq = nextSeq(runId);
            if (seq <= 0L) {
                return AppendResult.skipped();
            }
            frame.put("seq", seq);
            byte[] payload = payloadFactory == null ? null : payloadFactory.payload(frame);
            if (payloadFactory != null && payload == null) {
                return AppendResult.skipped();
            }
            append(runId, frame);
            return new AppendResult(seq, payload);
        }

        @Override
        public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
            return new ReadResult(readFrom(runId, afterSeq, limit), false, false, 0L, 0L);
        }

        @Override
        public ReadResult replayMeta(String runId, long afterSeq) {
            return new ReadResult(List.of(), false, false, 0L, 0L);
        }

        @Override
        public OptionalLong lastSeqIfKnown(String runId) {
            return OptionalLong.of(lastSeq(runId));
        }

        @Override
        public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
            List<RawFrame> out = new ArrayList<>();
            for (Map<String, Object> frame : readFrom(runId, afterSeq, limit)) {
                Object seq = frame.get("seq");
                long value = seq instanceof Number number ? number.longValue() : 0L;
                try {
                    out.add(new RawFrame(value, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(frame)));
                } catch (Exception ex) {
                    throw new IllegalStateException("raw frame serialize failed", ex);
                }
            }
            return out;
        }

        @Override
        public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
            return new RawReadResult(readRawFrom(runId, afterSeq, limit), false);
        }

        @Override
        public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
            return null;
        }

        @Override
        public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
            List<Map<String, Object>> out = new ArrayList<>();
            int max = limit <= 0 ? Integer.MAX_VALUE : limit;
            for (Map<String, Object> frame : this.store.events(runId)) {
                Object seq = frame.get("seq");
                long value = seq instanceof Number number ? number.longValue() : 0L;
                if (value <= afterSeq) {
                    continue;
                }
                out.add(frame);
                if (out.size() >= max) {
                    break;
                }
            }
            return out;
        }

        @Override
        public long lastSeq(String runId) {
            return Math.max(this.store.lastIssuedSeq(runId), this.store.lastEventSeq(runId));
        }

        @Override
        public void forget(String runId) {
        }
    }
}
