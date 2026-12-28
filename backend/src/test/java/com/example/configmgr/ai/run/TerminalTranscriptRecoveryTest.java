package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TerminalTranscriptRecoveryTest {

    private static final String RUN_ID = "run-transcript-recovery";

    private RunStore store;

    private RunRegistry registry;

    private ConversationTranscriptStore transcript;

    private ResilientChatService chatService;

    private InMemoryFrameStore frames;

    private List<TranscriptEntry> persisted;

    private int appendCalls;

    private int removeCalls;

    private final Logger recoveryLogger = (Logger) org.slf4j.LoggerFactory.getLogger(ResilientChatService.class);

    private final Logger emitterLogger = (Logger) org.slf4j.LoggerFactory.getLogger(SseChatEmitter.class);

    private final ListAppender<ILoggingEvent> recoveryLogs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        this.recoveryLogs.start();
        this.recoveryLogger.addAppender(this.recoveryLogs);
        this.emitterLogger.addAppender(this.recoveryLogs);
        this.store = mock(RunStore.class);
        this.registry = mock(RunRegistry.class);
        this.transcript = mock(ConversationTranscriptStore.class);
        this.frames = new InMemoryFrameStore();
        this.persisted = new ArrayList<>();
        this.appendCalls = 0;
        this.removeCalls = 0;
        when(this.store.pendingsLenient(anyString())).thenReturn(List.of());
        when(this.store.pendings(anyString())).thenReturn(List.of());
        when(this.store.ledger(anyString())).thenReturn(List.of());
        when(this.store.isWritePermitted(anyString(), anyString())).thenReturn(true);
        when(this.store.get(anyString())).thenAnswer(invocation -> snapshot(List.of(new UserMessage("问")), ""));
        when(this.store.leaseService()).thenReturn(null);
        when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
            this.appendCalls++;
            this.persisted.addAll(invocation.getArgument(3));
            return true;
        });
        when(this.transcript.isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong())).thenAnswer(invocation -> {
            this.removeCalls++;
            java.util.Set<String> ids = new LinkedHashSet<>(invocation.getArgument(3));
            this.persisted.removeIf(entry -> ids.contains(entry.entryId()));
            return true;
        });
        when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenAnswer(invocation ->
                new ConversationTranscriptStore.ReadPage(List.copyOf(this.persisted), this.persisted.size(), 1L,
                        null, false, false));
        this.chatService = service(this.store, this.registry);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        this.recoveryLogger.detachAppender(this.recoveryLogs);
        this.emitterLogger.detachAppender(this.recoveryLogs);
    }

    @Test
    void resumeEndpointRecoversPlainText() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        ResumeService resumeService = new ResumeService(this.store, this.registry,
                new MessageJsonCodec(), this.chatService, null, null, new AiProperties(),
                mock(CancellationRegistry.class), null);

        ResumeService.ResumeResult result;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            result = resumeService.resume(RUN_ID);
        }

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_DONE);
        assertThat(result.body()).containsEntry("resumed", true).containsEntry("historyComplete", true);
        assertThat(this.persisted).extracting(TranscriptEntry::text).contains("正文");
    }

    @Test
    void plainTextRecoverySucceedsWithLiveEmitter() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.persisted).extracting(TranscriptEntry::text).contains("正文");
    }

    @Test
    void healthyRecoveryClearsInheritedDegradedMetadata() {
        List<Message> history = List.of(new UserMessage("问"), assistant("正文", "plain"));
        RunSnapshot snapshot = snapshot(history, "正文");
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        List<TranscriptEntry> built = ReflectionTestUtils.invokeMethod(this.chatService, "buildTerminalEntries",
                RUN_ID, snapshot, history, true);
        TranscriptEntry degraded = built.getFirst().withOutcome(RunSnapshot.DONE, RUN_ID, false,
                ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        this.persisted.add(degraded);
        org.mockito.Mockito.doAnswer(invocation -> {
            this.appendCalls++;
            List<TranscriptEntry> incoming = invocation.getArgument(3);
            for (TranscriptEntry newer : incoming) {
                TranscriptEntry merged = newer;
                for (TranscriptEntry previous : this.persisted) {
                    if (newer.entryId().equals(previous.entryId())) {
                        merged = newer.withOutcome(newer.outcome(),
                                newer.errorCardKey() == null ? previous.errorCardKey() : newer.errorCardKey(),
                                newer.unconfirmed() == null ? previous.unconfirmed() : newer.unconfirmed(),
                                newer.errorCode() == null ? previous.errorCode() : newer.errorCode(),
                                newer.errorMessage() == null ? previous.errorMessage() : newer.errorMessage());
                    }
                }
                TranscriptEntry persistedEntry = merged;
                this.persisted.removeIf(entry -> entry.entryId().equals(persistedEntry.entryId()));
                this.persisted.add(persistedEntry);
            }
            return true;
        }).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().equals(RUN_ID + ":assistant:text-plain"))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.outcome()).isEqualTo(RunSnapshot.DONE);
                    assertThat(entry.errorCode()).isNull();
                    assertThat(entry.errorMessage()).isNull();
                    assertThat(entry.errorCardKey()).isNull();
                    assertThat(entry.unconfirmed()).isFalse();
                });
    }

    @Test
    void plainTextRecoverySucceedsWithRecreatedEmitter() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        when(this.registry.find(RUN_ID)).thenReturn(null);

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).extracting(TranscriptEntry::text).contains("正文");
    }

    @Test
    void reasoningIsPersistedAndRecoveredIntoVisibleSegmentsByDefault() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "真实推理"))
                .build();
        SseChatEmitter out = emitter();
        out.toolStart(pending);
        out.reasoningDelta("真实推理");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools, response("tool-1")), ""));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.reasoning()).isEqualTo("真实推理");
        assertThat(recovered.segments()).anyMatch(segment -> "reasoning".equals(segment.kind())
                && "真实推理".equals(segment.text()));
    }

    @Test
    void lateReasoningAndMultipleToolsRecoverPairingAndSegmentOrder() {
        PendingToolCall first = pending("tool-1");
        PendingToolCall second = pending("tool-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"), toolCall("tool-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "迟到推理",
                        TranscriptEntries.TRANSCRIPT_TEXT_ID_KEY, "tools-entry"))
                .build();
        SseChatEmitter out = emitter();
        out.toolStart(first);
        out.toolStart(second);
        out.reasoningDelta("迟到推理");
        out.isReasoningEnded();
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools,
                response("tool-1"), response("tool-2")), ""));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind())).hasSize(2);
        TranscriptEntry assistant = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && entry.toolCalls().size() == 2)
                .findFirst().orElseThrow();
        assertThat(assistant.reasoning()).isEqualTo("迟到推理");
        assertThat(assistant.segments()).extracting(TranscriptEntry.SegmentView::seq).isSorted();
        assertThat(this.persisted.stream().filter(entry -> "tool".equals(entry.kind()))
                .allMatch(entry -> !entry.segments().isEmpty())).isTrue();
    }

    @Test
    void correctionFragmentsKeepTheirOwnedTimeline() {
        AssistantMessage first = assistant("前".repeat(149), "first");
        AssistantMessage second = assistant("中".repeat(49), "second");
        AssistantMessage third = assistant("独".repeat(392), "third");
        SseChatEmitter out = emitter();
        emitText(out, "前".repeat(149));
        emitText(out, "中".repeat(49));
        emitText(out, "独".repeat(392));
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), first, second, third),
                "前".repeat(149) + "中".repeat(49) + "独".repeat(392));
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前")).toMap());

        Object result = recover(snapshot);

        assertThat(this.persisted).extracting(TranscriptEntry::text)
                .contains("前".repeat(149), "中".repeat(49), "独".repeat(392));
        assertThat(historyComplete(result)).isTrue();
    }

    @Test
    void transcriptSegmentsOrdersRealToolFramesByExpectedCallIds() {
        SseChatEmitter out = emitter();
        out.toolStart(pending("tool-b"));
        out.toolStart(pending("tool-a"));

        List<TranscriptEntry.SegmentView> segments = out.transcriptSegments(RUN_ID + ":assistant:tool-a",
                toolViews("tool-a", "tool-b"), "", null);

        assertThat(segments).isNotNull();
        assertThat(segments).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactly("tool-a", "tool-b");
    }

    @Test
    void transcriptSegmentsRejectsMissingExtraUnknownAndDuplicateCallIds() {
        SseChatEmitter out = emitter();
        out.toolStart(pending("tool-b"));
        out.toolStart(pending("tool-a"));
        String entryId = RUN_ID + ":assistant:tool-a";
        assertThat(out.transcriptSegments(entryId, toolViews("tool-a", "tool-b"), "", null)).isNotNull();

        assertThat(out.transcriptSegments(entryId, toolViews("tool-a"), "", null))
                .as("额外真实 tool 段仍失败")
                .isNull();
        assertThat(out.transcriptSegments(entryId, toolViews("tool-a", "tool-b", "tool-c"), "", null))
                .as("缺失或未知 expected toolCallId 仍失败")
                .isNull();
        assertThat(out.transcriptSegments(entryId, toolViews("tool-a", "tool-b", "tool-b"), "", null))
                .as("重复 expected toolCallId 仍失败")
                .isNull();
    }

    @Test
    void terminalRecoveryNormalizesOutOfOrderToolSegmentsToAssistantOrder() {
        PendingToolCall a = pending("tool-a");
        PendingToolCall b = pending("tool-b");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(a, b));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(a, b));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("tool-a", "function", AiToolNames.CREATE_TASK, "{}"),
                        new AssistantMessage.ToolCall("tool-b", "function", AiToolNames.CREATE_TASK, "{}")))
                .build();
        ToolResponseMessage responses = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tool-a", AiToolNames.CREATE_TASK, "ok"),
                        new ToolResponseMessage.ToolResponse("tool-b", AiToolNames.CREATE_TASK, "ok")))
                .build();
        SseChatEmitter out = emitter();
        out.toolStart(b);
        out.toolStart(a);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools, responses), ""));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId)
                .containsExactly("tool-a", "tool-b");
    }

    @Test
    @SuppressWarnings("unchecked")
    void transcriptSegmentsRejectsDuplicateActualAndExpectedToolCallsTogether() {
        SseChatEmitter out = emitter();
        out.toolStart(pending("tool-a"));
        String entryId = RUN_ID + ":assistant:tool-a";
        List<Object> timeline = (List<Object>) ReflectionTestUtils.getField(out, "transcriptTimeline");
        Object segment = timeline.getFirst();
        ReflectionTestUtils.setField(segment, "entryId", entryId);
        timeline.add(segment);

        assertThat(out.transcriptSegments(entryId, toolViews("tool-a", "tool-a"), "", null))
                .as("expected 与 actual 同时重复必须失败")
                .isNull();
    }

    private static List<TranscriptEntry.ToolCallView> toolViews(String... ids) {
        List<TranscriptEntry.ToolCallView> views = new ArrayList<>();
        for (String id : ids) {
            views.add(new TranscriptEntry.ToolCallView(id, "function", AiToolNames.CREATE_TASK, "{}"));
        }
        return views;
    }

    @Test
    void toolCandidateDoesNotClaimFollowingPlainAssistant() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("工具正文")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        AssistantMessage plain = assistant("后续正文", "following-plain");
        SseChatEmitter out = emitter();
        emitText(out, "工具正文");
        out.toolStart(pending);
        emitText(out, "后续正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools, response("tool-1"), plain),
                "工具正文后续正文"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .extracting(TranscriptEntry::text).contains("工具正文", "后续正文");
        TranscriptEntry recoveredTool = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recoveredTool.segments()).allMatch(segment -> segment.text() == null
                || !"后续正文".equals(segment.text()));
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind())).hasSize(1);
    }

    @Test
    void followingReasoningOnlyIsNotClaimedByToolWithoutCorrection() {
        Object result = recoverFollowingAssistant("", "后续思考", false);

        assertFollowingAssistantIsIndependent(result, "", "后续思考");
    }

    @Test
    void followingReasoningOnlyIsNotClaimedByToolWithCorrection() {
        Object result = recoverFollowingAssistant("", "后续思考", true);

        assertFollowingAssistantIsIndependent(result, "", "后续思考");
    }

    @Test
    void followingReasoningAndTextAreNotClaimedByToolWithoutCorrection() {
        Object result = recoverFollowingAssistant("后续正文", "后续思考", false);

        assertFollowingAssistantIsIndependent(result, "后续正文", "后续思考");
    }

    @Test
    void followingReasoningAndTextAreNotClaimedByToolWithCorrection() {
        Object result = recoverFollowingAssistant("后续正文", "后续思考", true);

        assertFollowingAssistantIsIndependent(result, "后续正文", "后续思考");
    }

    @Test
    void firstToolCandidateRejectsPreviousPlainTextWithoutCorrectionProof() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("prev", "previous");
        AssistantMessage current = AssistantMessage.builder().content("cur")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "prev");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), previous, current, response("host-1")), "prev"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void correctionPrefixRejectsActualThatDoesNotMatchDeclaredPrefixAndExpected() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage current = AssistantMessage.builder().content("cur")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "prev");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), current, response("host-1")), "prev");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void markerOnlyWithoutPrefixRejectsMismatchedPreviousText() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("prev", "previous");
        AssistantMessage current = AssistantMessage.builder().content("cur")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "prev");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), previous, current, response("host-1")), "prev");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of("exportCorrectionUsed", true)).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void parkedFullTextIsAcceptedAsCorrectionEvidence() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage current = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前缀后缀");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), current, response("host-1")), "前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of("exportCorrectionUsed", true, CorrectionPrefixes.PARKED_FULL_TEXT_KEY, "前缀后缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .singleElement().satisfies(entry -> assertThat(entry.text()).isEqualTo("前缀后缀"));
    }

    @Test
    void toolAssistantRecoversWhenSseContainsCorrectionPrefixMissingFromMessageJson() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前缀后缀");
        out.toolStart(pending);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), tools, response("tool-1")), "前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前缀后缀");
                    assertThat(entry.toolCalls()).hasSize(1);
                });
    }

    @Test
    void claimedPreviousEntryAllowsCorrectionPrefixWithoutClaimingPreviousSegment() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("前序", "previous");
        AssistantMessage current = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前序");
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:text-previous", List.of(), "前序", ""))
                .isNotNull();
        emitText(out, "前缀后缀");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), previous, current, response("host-1")),
                "前序前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前缀后缀");
                    assertThat(entry.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::text).containsExactly("前缀后缀");
                });
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().endsWith("text-previous"))
                .singleElement().satisfies(entry -> assertThat(entry.segments())
                        .extracting(TranscriptEntry.SegmentView::text).containsExactly("前序"));
    }

    @Test
    void claimedPreviousEntryAcceptsParkedFullTextAndRejectsMismatch() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("前序", "previous");
        AssistantMessage current = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前序");
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:text-previous", List.of(), "前序", ""))
                .isNotNull();
        emitText(out, "前缀后缀");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), previous, current, response("host-1")),
                "前序前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of("exportCorrectionUsed", true, CorrectionPrefixes.PARKED_FULL_TEXT_KEY, "前缀后缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前缀后缀");
                    assertThat(entry.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::text).containsExactly("前缀后缀");
                });

        PendingToolCall mismatchedHost = pending("host-2");
        SseChatEmitter mismatched = emitter();
        emitText(mismatched, "前序");
        assertThat(mismatched.transcriptSegments(RUN_ID + ":assistant:text-previous", List.of(), "前序", ""))
                .isNotNull();
        emitText(mismatched, "前缀错误");
        mismatched.toolStart(mismatchedHost);
        List<TranscriptEntry.ToolCallView> calls = List.of(new TranscriptEntry.ToolCallView("host-2", "function",
                AiToolNames.CREATE_TASK, "{}"));
        SseChatEmitter.CorrectionEvidence evidence = new SseChatEmitter.CorrectionEvidence("", "前缀后缀");

        assertThat(mismatched.transcriptToolContent(calls, "后缀", "", evidence)).isNull();
        assertThat(mismatched.transcriptSegments(RUN_ID + ":assistant:host-2", calls, "后缀", "", evidence))
                .isNull();
    }

    @Test
    void completeFirstToolDoesNotExpandIntoSecondHopAndReplayIsIdempotent() {
        String firstText = "前".repeat(62);
        String secondText = "后".repeat(138);
        PendingToolCall list = pending("list-1");
        list.setName(AiToolNames.LIST_CONFIG_DEFS);
        PendingToolCall create = pending("create-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(list, create));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(list, create));
        AssistantMessage first = AssistantMessage.builder().content(firstText)
                .toolCalls(List.of(new AssistantMessage.ToolCall("list-1", "function", AiToolNames.LIST_CONFIG_DEFS, "{}")))
                .build();
        AssistantMessage second = AssistantMessage.builder().content(secondText)
                .toolCalls(List.of(toolCall("create-1"))).build();
        SseChatEmitter out = emitter();
        out.delta(firstText);
        out.toolStart(list);
        out.delta(secondText);
        out.toolStart(create);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), first, response("list-1", AiToolNames.LIST_CONFIG_DEFS),
                second, response("create-1")), firstText + secondText);

        Object firstRecovery = recover(snapshot);
        assertThat(historyComplete(firstRecovery)).isTrue();
        assertToolEntryContent("list-1", firstText);
        assertToolEntryContent("create-1", secondText);
        int appends = this.appendCalls;
        int removes = this.removeCalls;
        List<TranscriptEntry> persisted = List.copyOf(this.persisted);
        assertThat(out.transcriptFullText()).isEqualTo(firstText + secondText);
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());

        Object replay = recover(snapshot);

        assertThat(historyComplete(replay)).isTrue();
        assertThat(this.persisted).isEqualTo(persisted);
        assertThat(this.appendCalls).isEqualTo(appends);
        assertThat(this.removeCalls).isEqualTo(removes);
    }

    @Test
    void mixedHostsAllowLateReasoningButNotFollowingReasoning() {
        PendingToolCall first = pending("host-1");
        PendingToolCall second = pending("host-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("甲乙")
                .toolCalls(List.of(toolCall("host-1"), toolCall("host-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "当前推理"))
                .build();
        AssistantMessage following = AssistantMessage.builder().content("")
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "后续推理",
                        TranscriptEntries.TRANSCRIPT_TEXT_ID_KEY, "following-reasoning"))
                .build();
        SseChatEmitter out = emitter();
        emitText(out, "甲");
        out.toolStart(first);
        out.toolStart(pending("ordinary-1"));
        emitText(out, "乙");
        out.toolStart(second);
        out.reasoningDelta("当前推理");
        out.isReasoningEnded();
        out.reasoningDelta("后续推理");
        out.isReasoningEnded();
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), response("host-2"), following), "甲乙"));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.reasoning()).isEqualTo("当前推理");
        assertThat(recovered.segments()).filteredOn(segment -> "reasoning".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::text).containsExactly("当前推理");
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().endsWith("following-reasoning"))
                .singleElement().satisfies(entry -> assertThat(entry.reasoning()).isEqualTo("后续推理"));
    }

    @Test
    void toolCandidateBridgesTextAcrossOrdinaryToolWithoutClaimingIt() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("前段后段")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前段");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "后段");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1")), "前段后段"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前段后段");
                    assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                            .containsExactly("host-1");
                    assertThat(entry.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::text).containsExactly("前段", "后段");
                    assertThat(entry.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1");
                });
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind()))
                .extracting(TranscriptEntry::toolCallId).containsExactly("host-1");
    }

    @Test
    void toolCandidateBridgesOrderedTextAcrossMultipleOrdinaryTools() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage first = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage second = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-2"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("甲乙丙")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "甲");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "乙");
        out.toolStart(pending("ordinary-2"));
        emitText(out, "丙");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), first, response("ordinary-1"),
                second, response("ordinary-2"), tools, response("host-1")), "甲乙丙"));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind())).findFirst().orElseThrow();
        assertThat(recovered.text()).isEqualTo("甲乙丙");
        assertThat(recovered.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::text).containsExactly("甲", "乙", "丙");
        assertThat(recovered.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1");
    }

    @Test
    void bridgedToolCandidateDoesNotClaimFollowingPlainAssistant() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("宿主正文")
                .toolCalls(List.of(toolCall("host-1"))).build();
        AssistantMessage plain = assistant("后续正文", "following-plain");
        SseChatEmitter out = emitter();
        emitText(out, "宿主");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "正文");
        out.toolStart(host);
        emitText(out, "后续正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), plain), "宿主正文后续正文"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .extracting(TranscriptEntry::text).containsExactly("宿主正文", "后续正文");
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::text).containsExactly("宿主", "正文");
    }

    @Test
    void toolCandidateDoesNotBridgeIntoClaimedAdjacentEntry() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("已认领", "previous");
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("已认领未归属当前")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "已认领");
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:text-previous", List.of(), "已认领", ""))
                .isNotEmpty();
        emitText(out, "未归属");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "当前");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), previous, ordinary, response("ordinary-1"),
                tools, response("host-1")), "已认领未归属当前"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void archivedClaimSurvivesLocalOwnershipProjection() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.toolStart(pending("host-1"));
        List<TranscriptEntry.ToolCallView> calls = List.of(
                new TranscriptEntry.ToolCallView("host-1", "function", AiToolNames.CREATE_TASK, "{}"));
        Object localTimeline = ReflectionTestUtils.getField(out, "transcriptTimeline");
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:first", calls, "正文", "")).isNotEmpty();

        ReflectionTestUtils.setField(out, "transcriptTimeline", localTimeline);
        assertThat(out.transcriptToolContent(calls, "正文", "")).isNotNull();
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());

        assertThat(out.transcriptSegments(RUN_ID + ":assistant:second", calls, "正文", "")).isNull();
    }

    /**
     * 工具结果回放的前提是"确实有工具调用"：null / 空表返回 null（没有可回放的段），
     * 单条匹配调用仍返回非空内容。
     */
    @Test
    void transcriptToolContentRequiresAtLeastOneCall() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.toolStart(pending("host-1"));
        List<TranscriptEntry.ToolCallView> calls = List.of(
                new TranscriptEntry.ToolCallView("host-1", "function", AiToolNames.CREATE_TASK, "{}"));

        assertThat(out.transcriptToolContent(null, "正文", "")).isNull();
        assertThat(out.transcriptToolContent(List.of(), "正文", "")).isNull();
        assertThat(out.transcriptToolContent(calls, "正文", "")).isNotNull();
    }

    @Test
    void toolCandidateStartsAfterClaimedEntryAndBridgesOrdinaryTool() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage previous = assistant("前一轮", "previous");
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("甲乙")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前一轮");
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:text-previous", List.of(), "前一轮", ""))
                .isNotEmpty();
        emitText(out, "甲");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "乙");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), previous, ordinary, response("ordinary-1"),
                tools, response("host-1")), "前一轮甲乙"));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.text()).isEqualTo("甲乙");
        assertThat(recovered.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::text).containsExactly("甲", "乙");
        assertThat(recovered.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1");
    }

    @Test
    void toolCandidateRejectsClaimedOrdinaryToolBetweenHostCalls() {
        PendingToolCall first = pending("host-1");
        PendingToolCall second = pending("host-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("甲乙")
                .toolCalls(List.of(toolCall("host-1"), toolCall("host-2"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "甲");
        out.toolStart(first);
        out.toolStart(pending("ordinary-1"));
        List<TranscriptEntry.ToolCallView> ordinaryCall = List.of(
                new TranscriptEntry.ToolCallView("ordinary-1", "function", AiToolNames.CREATE_TASK, "{}"));
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:previous", ordinaryCall, "", ""))
                .isNotEmpty();
        emitText(out, "乙");
        out.toolStart(second);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), response("host-2")), "甲乙"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void toolCandidateFiltersUnclaimedOrdinaryToolBetweenHostCalls() {
        PendingToolCall first = pending("host-1");
        PendingToolCall second = pending("host-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("甲乙")
                .toolCalls(List.of(toolCall("host-1"), toolCall("host-2"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "甲");
        out.toolStart(first);
        out.toolStart(pending("ordinary-1"));
        emitText(out, "乙");
        out.toolStart(second);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), response("host-2")), "甲乙"));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.text()).isEqualTo("甲乙");
        assertThat(recovered.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1", "host-2");
    }

    @Test
    void archivedClaimIsNotOverwrittenByConflictingLocalEntry() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.toolStart(pending("host-1"));
        List<TranscriptEntry.ToolCallView> calls = List.of(
                new TranscriptEntry.ToolCallView("host-1", "function", AiToolNames.CREATE_TASK, "{}"));
        String archivedEntry = RUN_ID + ":assistant:archived";
        String localEntry = RUN_ID + ":assistant:local";
        Object localTimeline = ReflectionTestUtils.getField(out, "transcriptTimeline");
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());
        assertThat(out.transcriptSegments(archivedEntry, calls, "正文", "")).isNotEmpty();

        ReflectionTestUtils.setField(out, "transcriptTimeline", localTimeline);
        assertThat(out.transcriptSegments(localEntry, calls, "正文", "")).isNotEmpty();
        assertThat(out.transcriptToolContent(calls, "正文", "")).isNull();
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());

        assertThat(out.transcriptSegments(archivedEntry, calls, "正文", "")).isNotEmpty();
        assertThat(out.transcriptSegments(localEntry, calls, "正文", "")).isNull();
    }

    @Test
    void archivedClaimAcceptsMatchingLocalOwnershipProjection() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.toolStart(pending("host-1"));
        List<TranscriptEntry.ToolCallView> calls = List.of(
                new TranscriptEntry.ToolCallView("host-1", "function", AiToolNames.CREATE_TASK, "{}"));
        String entryId = RUN_ID + ":assistant:owner";
        assertThat(out.transcriptToolContent(calls, "正文", "")).isNotNull();
        assertThat(out.transcriptSegments(entryId, calls, "正文", "")).isNotEmpty();
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());

        assertThat(out.transcriptSegments(entryId, calls, "正文", "")).isNotEmpty();
        assertThat(out.transcriptSegments(RUN_ID + ":assistant:other", calls, "正文", "")).isNull();
    }

    @Test
    void emptyToolCandidateDoesNotAbsorbFollowingPlainDelta() {
        PendingToolCall first = pending("host-1");
        PendingToolCall second = pending("host-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("host-1"), toolCall("host-2"))).build();
        AssistantMessage plain = assistant("后续正文", "following-plain");
        SseChatEmitter out = emitter();
        out.toolStart(first);
        out.toolStart(pending("ordinary-1"));
        out.toolStart(second);
        out.delta("后续正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), response("host-2"), plain), "后续正文"));

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .extracting(TranscriptEntry::text).containsExactly("", "后续正文");
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1", "host-2");
    }

    @Test
    void reasoningBridgesAcrossOrdinaryToolWithoutClaimingFollowingReasoning() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("正文")
                .toolCalls(List.of(toolCall("host-1")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "思考一思考二"))
                .build();
        AssistantMessage plain = AssistantMessage.builder().content("")
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "后续思考",
                        TranscriptEntries.TRANSCRIPT_TEXT_ID_KEY, "following-plain"))
                .build();
        SseChatEmitter out = emitter();
        out.reasoningDelta("思考一");
        out.isReasoningEnded();
        out.toolStart(pending("ordinary-1"));
        out.reasoningDelta("思考二");
        out.isReasoningEnded();
        emitText(out, "正文");
        out.toolStart(host);
        out.reasoningDelta("后续思考");
        out.isReasoningEnded();
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1"), plain), "正文"));

        assertThat(historyComplete(result)).isTrue();
        TranscriptEntry recovered = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(recovered.reasoning()).isEqualTo("思考一思考二");
        assertThat(recovered.segments()).filteredOn(segment -> "reasoning".equals(segment.kind()))
                .extracting(TranscriptEntry.SegmentView::text).containsExactly("思考一", "思考二");
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().endsWith("following-plain"))
                .singleElement().satisfies(entry -> assertThat(entry.reasoning()).isEqualTo("后续思考"));
    }

    @Test
    void correctionPrefixBridgesAcrossOrdinaryToolExactlyOnce() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前缀");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "后缀");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1")), "前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前缀后缀");
                    assertThat(entry.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::text).containsExactly("前缀", "后缀");
                    assertThat(entry.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly("host-1");
                });
    }

    @Test
    void correctionPrefixRecoveryIsIdempotentAcrossArchiveReread() {
        PendingToolCall host = pending("host-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(host));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(host));
        AssistantMessage ordinary = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        AssistantMessage tools = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("host-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "前缀");
        out.toolStart(pending("ordinary-1"));
        emitText(out, "后缀");
        out.toolStart(host);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), ordinary, response("ordinary-1"),
                tools, response("host-1")), "前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object first = recover(snapshot);
        assertThat(historyComplete(first)).isTrue();
        int appends = this.appendCalls;
        int removes = this.removeCalls;
        assertThat(out.transcriptFullText()).isEqualTo("前缀后缀");
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());

        Object second = recover(snapshot);

        assertThat(historyComplete(second)).isTrue();
        assertThat(this.appendCalls).isEqualTo(appends);
        assertThat(this.removeCalls).isEqualTo(removes);
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .singleElement().satisfies(entry -> assertThat(entry.text()).isEqualTo("前缀后缀"));
    }

    @Test
    void exportCorrectionKeepsSegmentedPrefixOnCorrectedCreate() {
        PendingToolCall rejected = pending("rejected-form");
        rejected.setName(AiToolNames.GENERATIVE_FORM);
        rejected.setTranscriptSegmentRequired(false);
        rejected.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
        rejected.setOutcome(ToolOutcome.REJECTED.wire());
        rejected.setResultText("internal rejection");
        PendingToolCall corrected = pending("corrected-create");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(rejected, corrected));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(rejected, corrected));
        AssistantMessage first = AssistantMessage.builder().content("前缀")
                .toolCalls(List.of(new AssistantMessage.ToolCall("rejected-form", "function",
                        AiToolNames.GENERATIVE_FORM, "{}")))
                .build();
        AssistantMessage retry = AssistantMessage.builder().content("后缀")
                .toolCalls(List.of(toolCall("corrected-create")))
                .build();
        SseChatEmitter out = emitter();
        emitText(out, "前缀");
        emitText(out, "后缀");
        out.toolStart(corrected);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), first, response("rejected-form"),
                retry, response("corrected-create")), "前缀后缀");
        snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().endsWith("assistant:corrected-create"))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo("前缀后缀");
                    assertThat(entry.segments()).filteredOn(segment -> "text".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::text).containsExactly("前缀", "后缀");
                });
        assertThat(this.persisted).filteredOn(entry -> entry.entryId().endsWith("assistant:rejected-form"))
                .singleElement().satisfies(entry -> assertThat(entry.segments()).isEmpty());
    }

    @Test
    void formSchemaRejectedPairNeedsNoSseSegmentAndRecoveryIsIdempotent() {
        Object first = recoverInternalRejection(AiToolNames.GENERATIVE_FORM, ErrorCodes.FORM_SCHEMA_REJECTED);
        assertThat(historyComplete(first)).isTrue();
        int appends = this.appendCalls;
        int removes = this.removeCalls;

        Object second = recover(internalRejectionSnapshot(AiToolNames.GENERATIVE_FORM, ErrorCodes.FORM_SCHEMA_REJECTED));

        assertThat(historyComplete(second)).isTrue();
        assertThat(this.appendCalls).isEqualTo(appends);
        assertThat(this.removeCalls).isEqualTo(removes);
        assertInternalRejectionEntries(AiToolNames.GENERATIVE_FORM);
    }

    @Test
    void formSlotsAlreadyKnownPairNeedsNoSseSegment() {
        Object result = recoverInternalRejection(AiToolNames.GENERATIVE_FORM, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);

        assertThat(historyComplete(result)).isTrue();
        assertInternalRejectionEntries(AiToolNames.GENERATIVE_FORM);
    }

    @Test
    void userVisibleRejectionStillRequiresSseSegment() {
        PendingToolCall rejected = rejectedWithVisibleSegment("internal-1", AiToolNames.GENERATIVE_FORM,
                "USER_VISIBLE_REJECTION");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(rejected));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(rejected));
        SseChatEmitter out = emitter();
        emitText(out, "最终正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(internalRejectionSnapshot(AiToolNames.GENERATIVE_FORM, "USER_VISIBLE_REJECTION"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void unmarkedToolWithoutSseSegmentIsRejected() {
        PendingToolCall ordinary = pending("ordinary-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(ordinary));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(ordinary));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("ordinary-1"))).build();
        SseChatEmitter out = emitter();
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools, response("ordinary-1")), ""));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void duplicateAndCrossInstanceRecoveryDoesNotWriteAgain() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文");
        Object first = recover(snapshot);
        assertThat(historyComplete(first)).isTrue();
        int appends = this.appendCalls;
        int removes = this.removeCalls;

        Object duplicate = recover(snapshot);
        ResilientChatService otherInstance = service(this.store, this.registry);
        Object crossInstance;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            crossInstance = ReflectionTestUtils.invokeMethod(otherInstance, "recoverTerminalTranscript", snapshot);
        }

        assertThat(historyComplete(duplicate)).isTrue();
        assertThat(historyComplete(crossInstance)).isTrue();
        assertThat(this.appendCalls).isEqualTo(appends);
        assertThat(this.removeCalls).isEqualTo(removes);
    }

    @Test
    void finalTextMismatchIsRejectedWithoutWrites() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "不一致"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=final_text_mismatch") && line.contains("count=2"))
                .noneMatch(line -> line.contains("不一致") || line.contains("正文"));
    }

    @Test
    void unresolvedEntryLogsStageAndEntryIdWithoutContent() {
        SseChatEmitter out = emitter();
        emitText(out, "SSE正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("模型正文", "plain")), "SSE正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=entry_unresolved")
                        && line.contains("entryId=" + RUN_ID + ":assistant:text-plain"))
                .noneMatch(line -> line.contains("SSE正文") || line.contains("模型正文")
                        || line.contains("incomplete"));
    }

    @Test
    void missingFramesAreRejectedWithoutWrites() {
        emitter().error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void archiveReadExceptionLogsOnlySafeScalars() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        FrameStore unreadable = mock(FrameStore.class);
        when(unreadable.readFromWithStatus(anyString(), any(Long.class), any(Integer.class)))
                .thenThrow(new IllegalStateException("敏感异常原文"));
        ReflectionTestUtils.setField(out, "frames", unreadable);

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=archive_unreadable"))
                .noneMatch(line -> line.contains("敏感异常原文") || line.contains("正文"));
        assertThat(this.recoveryLogs.list).anyMatch(event -> event.getThrowableProxy() != null
                && "java.lang.IllegalStateException".equals(event.getThrowableProxy().getClassName()));
    }

    @Test
    void truncatedFramesAreRejectedWithoutWrites() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        FrameStore truncated = mock(FrameStore.class);
        when(truncated.readFromWithStatus(anyString(), any(Long.class), any(Integer.class)))
                .thenReturn(new FrameStore.ReadResult(List.of(), false, true, 0L, 0L));
        ReflectionTestUtils.setField(out, "frames", truncated);

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=archive_unreadable"));
    }

    @Test
    void terminalTimelineReusesStrictlyMatchingPersistedToolSegmentsWhenArchiveIsTruncated() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        org.mockito.Mockito.clearInvocations(this.transcript);

        List<TranscriptEntry> completed = completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries());

        assertThat(completed).isNotNull();
        TranscriptEntry actual = completed.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(actual.segments()).isEqualTo(fixture.persistedAssistant().segments());
        assertThat(actual.segments()).filteredOn(segment -> "reasoning".equals(segment.kind()))
                .singleElement().satisfies(segment -> {
                    assertThat(segment.startedAt()).isNotNull();
                    assertThat(segment.endedAt()).isNotNull();
                    assertThat(segment.lastFrameAt()).isNotNull();
                });
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.times(1))
                .readPage(anyString(), anyLong(), anyLong(), any(), any());
    }

    @Test
    void terminalTimelineReusesPersistedReasoningOnlyToolSegmentsWhenArchiveIsTruncated() {
        PersistedTimelineFixture fixture = persistedTimelineFixture("", "首个创建前的纯思考");

        List<TranscriptEntry> completed = completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries());

        assertThat(completed).isNotNull();
        TranscriptEntry actual = completed.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(actual.text()).isEmpty();
        assertThat(actual.reasoning()).isEqualTo("首个创建前的纯思考");
        assertThat(actual.segments()).isEqualTo(fixture.persistedAssistant().segments());
        assertThat(actual.segments()).extracting(TranscriptEntry.SegmentView::kind)
                .containsExactly("reasoning", "tool");
    }

    @Test
    void terminalTimelineKeepsPersistedVisibleContentWhenFreshAggregationDiffers() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        List<TranscriptEntry> fresh = new ArrayList<>(fixture.freshEntries());
        fresh.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? entry.withContent("后来重建正文", "后来重建推理") : entry);
        SseChatEmitter currentPath = mock(SseChatEmitter.class);
        when(this.registry.find(RUN_ID)).thenReturn(currentPath);

        List<TranscriptEntry> completed = completeTerminalTimeline(fixture.snapshot(), fresh);

        assertThat(completed).isNotNull();
        TranscriptEntry actual = completed.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(actual.text()).isEqualTo(fixture.persistedAssistant().text());
        assertThat(actual.reasoning()).isEqualTo(fixture.persistedAssistant().reasoning());
        assertThat(actual.segments()).isEqualTo(fixture.persistedAssistant().segments());
        assertThat(actual.atMs()).isEqualTo(fixture.persistedAssistant().atMs());
        assertThat(actual.turnStartedAtMs()).isEqualTo(fixture.persistedAssistant().turnStartedAtMs());
        org.mockito.Mockito.verify(currentPath, org.mockito.Mockito.never()).transcriptToolContent(
                org.mockito.ArgumentMatchers.anyList(), anyString(), any(), any());
        org.mockito.Mockito.verify(currentPath, org.mockito.Mockito.never()).transcriptSegments(
                anyString(), org.mockito.ArgumentMatchers.anyList(), anyString(), any(), any());
    }

    @Test
    void terminalTimelineReusesPersistedToolSegmentsWhenPersistedTextIsNull() {
        PersistedTimelineFixture fixture = persistedTimelineFixture("", "");
        this.persisted.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? entry.withContent(null, "") : entry);
        TranscriptEntry persisted = this.persisted.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(persisted.text()).isNull();
        assertThat(persisted.reasoning()).isEmpty();
        assertThat(persisted.segments()).extracting(TranscriptEntry.SegmentView::kind)
                .doesNotContain("text");

        List<TranscriptEntry> completed = completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries());

        assertThat(completed).isNotNull();
        TranscriptEntry actual = completed.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(actual.text()).isNull();
        assertThat(actual.reasoning()).isEmpty();
        assertThat(actual.segments()).isEqualTo(persisted.segments());
    }

    @Test
    void terminalTimelineReusesPersistedToolSegmentsWhenPersistedReasoningIsNull() {
        PersistedTimelineFixture fixture = persistedTimelineFixture("", "");
        this.persisted.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? entry.withContent("", null) : entry);
        TranscriptEntry persisted = this.persisted.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(persisted.text()).isEmpty();
        assertThat(persisted.reasoning()).isNull();
        assertThat(persisted.segments()).extracting(TranscriptEntry.SegmentView::kind)
                .doesNotContain("reasoning");

        List<TranscriptEntry> completed = completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries());

        assertThat(completed).isNotNull();
        TranscriptEntry actual = completed.stream()
                .filter(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId()))
                .findFirst().orElseThrow();
        assertThat(actual.text()).isEmpty();
        assertThat(actual.reasoning()).isNull();
        assertThat(actual.segments()).isEqualTo(persisted.segments());
    }

    @Test
    void terminalTimelineRejectsPersistedEntryWhoseTextDoesNotMatchSegments() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        this.persisted.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? entry.withContent("不一致的持久化正文", entry.reasoning()) : entry);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Terminal transcript entries unresolved");
    }

    @Test
    void terminalTimelineRejectsPersistedEntryWithDifferentToolId() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        List<TranscriptEntry> fresh = new ArrayList<>(fixture.freshEntries());
        fresh.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? withToolCalls(entry, List.of(new TranscriptEntry.ToolCallView(
                "different-tool", "function", AiToolNames.CREATE_TASK, "{}"))) : entry);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> completeTerminalTimeline(fixture.snapshot(), fresh))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Terminal transcript entries unresolved");
    }

    @Test
    void terminalTimelineRejectsPersistedEntryWhoseReasoningDoesNotMatchSegments() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        this.persisted.replaceAll(entry -> entry.entryId().equals(fixture.persistedAssistant().entryId())
                ? entry.withContent(entry.text(), "不一致的持久化推理") : entry);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Terminal transcript entries unresolved");
    }

    @Test
    void terminalTimelineStillFailsWhenArchiveIsTruncatedWithoutPersistedEntry() {
        PersistedTimelineFixture fixture = persistedTimelineFixture();
        this.persisted.clear();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> completeTerminalTimeline(fixture.snapshot(), fixture.freshEntries()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Terminal transcript entries unresolved");
    }

    @Test
    void missingToolPairingIsRejectedWithoutWrites() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        SseChatEmitter out = emitter();
        out.toolStart(pending);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools), ""));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=tool_pairs_incomplete"));
    }

    @Test
    void removeFailureStopsBeforeAppend() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("正文")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.toolStart(pending);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        this.persisted.add(TranscriptEntries.assistant(RUN_ID, 1L, 1L, "正文", List.of(), null)
                .withSegments(List.of(new TranscriptEntry.SegmentView("text", "正文", null, 2L))));
        org.mockito.Mockito.doAnswer(invocation -> {
            this.removeCalls++;
            return false;
        }).when(this.transcript).isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong());

        Object result = recover(snapshot(List.of(new UserMessage("问"), tools, response("tool-1")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.removeCalls).isEqualTo(1);
        assertThat(this.appendCalls).isZero();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=append_failed"));
    }

    @Test
    void appendFailureIsDegradedWithoutRollbackClaim() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        org.mockito.Mockito.doAnswer(invocation -> {
            this.appendCalls++;
            return false;
        }).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=append_failed"));
    }

    @Test
    void reconcileReadFailureLogsDistinctStage() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenReturn(null);

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=reconcile_failed"));
    }

    @Test
    void rereadFailureLogsDistinctStage() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any())).thenAnswer(invocation ->
                reads.getAndIncrement() == 0
                        ? new ConversationTranscriptStore.ReadPage(List.of(), 0, 1L, null, false, false) : null);

        Object result = recover(snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文"));

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=reread_failed"));
    }

    @Test
    void purgeIsRejectedWithoutWrites() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        ResumeService resumeService = new ResumeService(this.store, this.registry,
                new MessageJsonCodec(), this.chatService, null, null, new AiProperties(),
                mock(CancellationRegistry.class), null);
        SessionPurgeGuard purgeGuard = mock(SessionPurgeGuard.class);
        when(purgeGuard.isArmed("s-transcript-recovery")).thenReturn(true);
        ReflectionTestUtils.setField(resumeService, "sessionPurgeGuard", purgeGuard);

        ResumeService.ResumeResult result;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            result = resumeService.resume(RUN_ID);
        }

        assertThat(result.body()).containsEntry("historyComplete", false);
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void crossTenantRecoveryIsRejectedWithoutWrites() {
        SseChatEmitter out = emitter();
        emitText(out, "正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), assistant("正文", "plain")), "正文");

        Object result;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            result = ReflectionTestUtils.invokeMethod(this.chatService, "recoverTerminalTranscript", snapshot);
        }

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
    }

    @Test
    void multiToolRunWithTrailingFinalTextRecoversWithoutMismatch() {
        String finalText = "终".repeat(176);
        String reasoning = "思".repeat(237);
        List<PendingToolCall> pendings = List.of(
                pendingCall("call-1", AiToolNames.CREATE_TASK, PendingToolCall.KIND_CONFIRM),
                pendingCall("host-nav-129", AiToolNames.NAVIGATE_TO, PendingToolCall.KIND_FRONTEND),
                pendingCall("host-def-form-129", AiToolNames.GENERATIVE_FORM, PendingToolCall.KIND_FRONTEND),
                pendingCall("host-start-export-129", AiToolNames.START_EXPORT, PendingToolCall.KIND_BACKEND));
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(pendings);
        when(this.store.pendings(RUN_ID)).thenReturn(pendings);
        List<Message> history = new ArrayList<>();
        history.add(new UserMessage("问"));
        for (int i = 0; i < pendings.size(); i++) {
            PendingToolCall pending = pendings.get(i);
            AssistantMessage.Builder assistant = AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(pending.getToolCallId(), "function",
                            pending.getName(), "{}")));
            if (i == 0) {
                assistant.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, reasoning));
            }
            history.add(assistant.build());
            history.add(response(pending.getToolCallId(), pending.getName()));
        }
        SseChatEmitter out = emitter();
        out.reasoningDelta(reasoning);
        out.isReasoningEnded();
        for (PendingToolCall pending : pendings) {
            out.toolStart(pending);
            out.toolResult(pending, false, "ok");
        }
        emitText(out, finalText);
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(history, finalText);

        Object result = recover(snapshot);

        String archived = out.archivedTranscriptFullText();
        int compared = Math.min(finalText.length(), archived == null ? 0 : archived.length());
        int firstDiff = 0;
        while (firstDiff < compared && finalText.charAt(firstDiff) == archived.charAt(firstDiff)) {
            firstDiff++;
        }
        System.out.println("[A-diag] finalChars=" + finalText.length()
                + " archivedChars=" + (archived == null ? -1 : archived.length())
                + " firstDiff=" + firstDiff + " historyEntries=" + history.size()
                + " persistedEntries=" + this.persisted.size()
                + " assistantEntryIds=" + this.persisted.stream()
                        .filter(entry -> "assistant".equals(entry.kind()))
                        .map(TranscriptEntry::entryId).toList());

        assertThat(historyComplete(result)).as("不得因 final_text_mismatch / entry_unresolved 拒绝恢复").isTrue();
        List<TranscriptEntry> assistants = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind())).toList();
        assertThat(assistants).as("terminal entries 必须含最终 assistant")
                .anyMatch(entry -> entry.toolCalls().isEmpty() && finalText.equals(entry.text()));
        StringBuilder written = new StringBuilder();
        for (TranscriptEntry entry : assistants) {
            written.append(entry.text());
        }
        assertThat(written.toString()).as("写回后的最终正文必须与快照一致").isEqualTo(finalText);
    }

    @Test
    void partialPlainAssistantPlusArchiveTailRecoversRemainingFinalText() {
        SseChatEmitter out = emitter();
        emitText(out, "前");
        emitText(out, "后");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        emitter(this.frames);
        List<Message> history = List.of(new UserMessage("问"), assistant("前", "partial"));
        RunSnapshot snapshot = snapshot(history, "前后");

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        List<String> assistantTexts = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()))
                .map(TranscriptEntry::text).toList();
        assertThat(assistantTexts).as("已有部分正文 + 归档尾部都要写回").containsExactly("前", "后");
        assertThat(String.join("", assistantTexts)).isEqualTo("前后");

        int appends = this.appendCalls;
        Object second = recover(snapshot);
        assertThat(historyComplete(second)).isTrue();
        assertThat(this.appendCalls).as("重复恢复不得重复追加").isEqualTo(appends);
        assertThat(this.persisted.stream().filter(entry -> "assistant".equals(entry.kind()))
                .map(TranscriptEntry::text).toList()).containsExactly("前", "后");
    }

    @Test
    void plainFinalAssistantInHistoryWithSameArchiveTailRecoversOnceAndIsIdempotent() {
        String finalText = "最终正文";
        PendingToolCall tool = pendingCall("tool-1", AiToolNames.CREATE_TASK, PendingToolCall.KIND_FRONTEND);
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(tool));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(tool));
        AssistantMessage toolAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        List<Message> history = List.of(new UserMessage("问"), toolAssistant, response("tool-1"),
                assistant(finalText, "final"));
        RunSnapshot snapshot = snapshot(history, finalText);
        seedArchiveFrames(List.of(Map.of("kind", "text", "text", "工具前正文"),
                Map.of("toolCallId", "tool-1"), Map.of("kind", "text", "text", finalText)));
        emitter();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.removeCalls).isZero();
        assertThat(plainAssistantTexts()).containsExactly(finalText);
        int appends = this.appendCalls;
        int removes = this.removeCalls;

        Object second = recover(snapshot);

        assertThat(historyComplete(second)).isTrue();
        assertThat(this.appendCalls).isEqualTo(appends);
        assertThat(this.removeCalls).isEqualTo(removes);
        assertThat(plainAssistantTexts()).containsExactly(finalText);
        assertThat(this.persisted).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
    }

    @Test
    void recoveryRejectsDifferentFinalTextWhenJoinedAndTrailingMatchEachOther() {
        String actualTail = "实际尾段";
        PendingToolCall tool = pendingCall("tool-1", AiToolNames.CREATE_TASK, PendingToolCall.KIND_FRONTEND);
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(tool));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(tool));
        AssistantMessage toolAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        List<Message> history = List.of(new UserMessage("问"), toolAssistant, response("tool-1"),
                assistant(actualTail, "final"));
        RunSnapshot snapshot = snapshot(history, "期望终稿");
        seedArchiveFrames(List.of(Map.of("kind", "text", "text", "工具前正文"),
                Map.of("toolCallId", "tool-1"), Map.of("kind", "text", "text", actualTail)));
        emitter();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.persisted).isEmpty();
        assertRecoveryStage("final_text_mismatch");
    }

    @Test
    void recoveryRejectsPrefixOnlyEvidenceThatCannotCompleteFinalText() {
        List<Message> history = List.of(new UserMessage("问"), assistant("前缀", "partial"));
        RunSnapshot snapshot = snapshot(history, "前缀完整终稿");
        seedArchiveFrames(List.of(Map.of("kind", "text", "text", "前缀残片")));
        emitter();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.persisted).isEmpty();
        assertRecoveryStage("final_text_mismatch");
    }

    @Test
    void recoveryRejectsPlainFinalAssistantWhenArchiveHasNoTrailingText() {
        String finalText = "最终正文";
        PendingToolCall tool = pendingCall("tool-1", AiToolNames.CREATE_TASK, PendingToolCall.KIND_FRONTEND);
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(tool));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(tool));
        AssistantMessage toolAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        List<Message> history = List.of(new UserMessage("问"), toolAssistant, response("tool-1"),
                assistant(finalText, "final"));
        RunSnapshot snapshot = snapshot(history, finalText);
        seedArchiveFrames(List.of(Map.of("kind", "text", "text", "工具前正文"),
                Map.of("toolCallId", "tool-1")));
        emitter();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.persisted).isEmpty();
        assertRecoveryStage("final_text_mismatch");
    }

    @Test
    void emptyFinalTextWithReasoningOnlyTailStaysFinalTextMismatch() {
        this.persisted.add(TranscriptEntries.assistant(RUN_ID, 1L, 2L, "历史其他正文", List.of(), null));
        PendingToolCall tool = pendingCall("tool-1", AiToolNames.CREATE_TASK, PendingToolCall.KIND_FRONTEND);
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(tool));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(tool));
        AssistantMessage toolAssistant = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        List<Message> history = List.of(new UserMessage("问"), toolAssistant, response("tool-1"));
        RunSnapshot snapshot = snapshot(history, "");
        seedArchiveFrames(List.of(Map.of("kind", "text", "text", "工具前正文"),
                Map.of("toolCallId", "tool-1"), Map.of("kind", "reasoning", "text", "只有推理")));
        emitter();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.removeCalls).isZero();
        assertThat(this.persisted).singleElement()
                .satisfies(entry -> assertThat(entry.text()).isEqualTo("历史其他正文"));
        assertRecoveryStage("final_text_mismatch");
    }

    /**
     * 正向 characterization（手工 seed 完整归档，不覆盖“尾段尚未落档”的失败写点；
     * 真实 R5 复现见 {@code EmptyReplyTerminalTest#reasoningTailIsArchivedBeforeFailureTranscriptWrite}）：
     * 两次 attempt 的 reasoning 在归档里合并为一段（157 帧），失败 assistant 正文为空、
     * 失败事实只在 metadata 里。失败终态写展示历史时回放成 USER + 1 条失败 ASSISTANT，
     * 元数据保留且重复收敛不产生重复条目。
     */
    @Test
    void failedEmptyReplyTimelineReplaysUserAndFailedAssistantWithoutDuplication() {
        String first = "推".repeat(19719);
        String second = "理".repeat(21643);
        String reasoning = first + second;
        String errorMessage = "上游明确以 finishReason=length 结束且正文为空，按输出截断失败收尾。";
        String messageId = "assistant-" + RUN_ID;
        List<Map<String, Object>> archive = new ArrayList<>();
        long seq = 1L;
        archive.add(transcriptFrame(seq++, "start", Map.of("sessionId", "s-transcript-recovery")));
        archive.add(transcriptFrame(seq++, "message_start", Map.of("kind", "reasoning", "messageId", messageId)));
        for (String chunk : reasoningChunks(first, 76)) {
            archive.add(transcriptFrame(seq++, "delta",
                    Map.of("kind", "reasoning", "messageId", messageId, "text", chunk)));
        }
        archive.add(transcriptFrame(seq++, "retry", Map.of(
                "code", ErrorCodes.EMPTY_REPLY, "nextAttempt", 2, "emptyReply", true,
                "reason", "模型本轮未产出正文，仅重跑模型步（不重执行工具、不追加用户消息）",
                "elapsedMs", 1L, "usage", Map.of())));
        for (String chunk : reasoningChunks(second, 76)) {
            archive.add(transcriptFrame(seq++, "delta",
                    Map.of("kind", "reasoning", "messageId", messageId, "text", chunk)));
        }
        archive.add(transcriptFrame(seq++, "message_end",
                Map.of("kind", "reasoning", "messageId", messageId, "chars", reasoning.length())));
        archive.add(transcriptFrame(seq++, "error", Map.of(
                "code", ErrorCodes.EMPTY_REPLY, "message", errorMessage,
                "truncated", true, "terminalSignal", "finishReason=LENGTH")));
        assertThat(archive).hasSize(157);
        for (Map<String, Object> frame : archive) {
            this.frames.seed(RUN_ID, frame);
        }

        AssistantMessage failed = AssistantMessage.builder().content("").properties(Map.of(
                TranscriptEntries.ERROR_CODE_KEY, ErrorCodes.EMPTY_REPLY,
                TranscriptEntries.ERROR_MESSAGE_KEY, errorMessage,
                ResilientChatService.REASONING_METADATA_KEY, reasoning)).build();
        List<Message> history = List.of(new SystemMessage("系统"), new UserMessage("问"), failed);
        RunSnapshot snapshot = snapshot(history, "");
        snapshot.setStatus(RunSnapshot.FAILED);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        org.mockito.Mockito.doAnswer(invocation -> {
            this.appendCalls++;
            java.util.Map<String, TranscriptEntry> byId = new java.util.LinkedHashMap<>();
            for (TranscriptEntry entry : this.persisted) {
                byId.put(entry.entryId(), entry);
            }
            for (TranscriptEntry entry : (List<TranscriptEntry>) invocation.getArgument(3)) {
                byId.put(entry.entryId(), entry);
            }
            this.persisted.clear();
            this.persisted.addAll(byId.values());
            return true;
        }).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
        emitter();

        this.chatService.recordFailureTerminal(snapshot, history);

        assertThat(this.appendCalls)
                .as("失败终态应写入展示历史（0 次 append = completeTimeline 等前置拒绝）")
                .isEqualTo(1);
        assertThat(this.persisted).extracting(TranscriptEntry::kind).containsExactly("user", "assistant");
        TranscriptEntry replayed = this.persisted.get(1);
        assertThat(replayed.text()).isEmpty();
        assertThat(replayed.errorCode()).isEqualTo(ErrorCodes.EMPTY_REPLY);
        assertThat(replayed.errorMessage()).isEqualTo(errorMessage);
        assertThat(replayed.reasoning()).isEqualTo(reasoning);
        assertThat(replayed.segments()).filteredOn(segment -> "reasoning".equals(segment.kind())).hasSize(1);

        this.chatService.recordFailureTerminal(snapshot, history);

        assertThat(this.persisted).as("重复收敛不得产生重复条目").hasSize(2);
        assertThat(this.persisted).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind()))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.errorCode()).isEqualTo(ErrorCodes.EMPTY_REPLY);
                    assertThat(entry.errorMessage()).isEqualTo(errorMessage);
                    assertThat(entry.reasoning()).isEqualTo(reasoning);
                });
    }

    @Test
    void terminalWritePointKeepsExistingFinalAssistantSegments() {
        PendingToolCall first = pending("tool-1");
        PendingToolCall second = pending("tool-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"), toolCall("tool-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "推理"))
                .build();
        AssistantMessage finalAssistant = assistant("尾段", "final");
        List<Message> history = List.of(new UserMessage("问"), tools, response("tool-1"),
                response("tool-2"), finalAssistant);
        RunSnapshot snapshot = snapshot(history, "尾段");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        SseChatEmitter out = emitter();
        out.reasoningDelta("推理");
        out.isReasoningEnded();
        out.toolStart(first);
        out.toolStart(second);
        out.delta("尾段");
        dedupeAppends();
        List<TranscriptEntry> built = ReflectionTestUtils.invokeMethod(this.chatService, "buildTerminalEntries",
                RUN_ID, snapshot, history, true);
        assertThat(built.getLast().kind()).isEqualTo("assistant");
        assertThat(built.getLast().text()).isEqualTo("尾段");
        assertThat(built.getLast().runId()).isEqualTo(RUN_ID);
        assertThat(out.transcriptTrailingContent().text()).isEqualTo("尾段");

        Object result = recordTerminal(history);

        assertThat(ReflectionTestUtils.getField(result, "errorCode")).isNull();
        assertThat(this.appendCalls).isEqualTo(1);
        List<TranscriptEntry> assistants = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind())).toList();
        assertThat(assistants).hasSize(2);
        TranscriptEntry finalEntry = assistants.stream()
                .filter(entry -> entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(finalEntry.text()).isEqualTo("尾段");
        assertThat(finalEntry.segments()).isNotEmpty();
        assertThat(this.persisted.stream().filter(entry -> "assistant".equals(entry.kind()))
                .map(TranscriptEntry::text).reduce("", String::concat)).isEqualTo("尾段");
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind())).hasSize(2);
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind()))
                .allMatch(entry -> !entry.segments().isEmpty());
    }

    @Test
    void terminalWritePointPreclaimsTrailingSegmentBeforeToolCandidates() {
        PendingToolCall first = pending("tool-1");
        PendingToolCall second = pending("tool-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"), toolCall("tool-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "推理"))
                .build();
        List<Message> history = List.of(new UserMessage("问"), tools, response("tool-1"),
                response("tool-2"));
        RunSnapshot snapshot = snapshot(history, "尾段");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        SseChatEmitter out = emitter();
        out.reasoningDelta("推理");
        out.isReasoningEnded();
        out.toolStart(first);
        out.toolStart(second);
        out.delta("尾段");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        List<?> timeline = (List<?>) ReflectionTestUtils.getField(out, "transcriptTimeline");
        List<Object> withoutReasoning = new ArrayList<>();
        for (Object segment : timeline) {
            String kind = (String) ReflectionTestUtils.getField(segment, "kind");
            if ("tool".equals(kind) || "text".equals(kind)) {
                withoutReasoning.add(segment);
            }
        }
        ReflectionTestUtils.setField(out, "transcriptTimeline", withoutReasoning);
        ReflectionTestUtils.setField(out, "archivedTranscriptTimeline", List.of());
        ReflectionTestUtils.setField(out, "archivedTranscriptGeneration", -1L);
        dedupeAppends();

        Object result = recordTerminal(history);

        assertThat(ReflectionTestUtils.getField(result, "errorCode")).isNull();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind())).hasSize(2);
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind()))
                .allMatch(entry -> !entry.segments().isEmpty());
        assertThat(this.persisted.stream().filter(entry -> "assistant".equals(entry.kind()))
                .map(TranscriptEntry::text).reduce("", String::concat)).isEqualTo("尾段");

        Object again = recordTerminal(history);

        assertThat(ReflectionTestUtils.getField(again, "errorCode")).isNull();
        assertThat(this.persisted).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
    }

    @Test
    void recoveryRejectsFinalTextOnlyPersistedByAnotherRun() {
        this.persisted.add(TranscriptEntries.assistant("other-run", 1L, 2L, "前后", List.of(), null));
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of());
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        List<Message> history = List.of(new UserMessage("问"), assistant("前", "partial"));
        RunSnapshot snapshot = snapshot(history, "前后");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        SseChatEmitter out = emitter();
        emitText(out, "前");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.persisted).hasSize(1);
    }

    @Test
    void recoveryAllowsLocalTrailingAssistantWhenArchiveLacksTail() {
        PendingToolCall first = pending("tool-1");
        PendingToolCall second = pending("tool-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"), toolCall("tool-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "推理"))
                .build();
        List<Message> history = List.of(new UserMessage("问"), tools, response("tool-1"),
                response("tool-2"));
        RunSnapshot snapshot = snapshot(history, "最终尾段");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        SseChatEmitter out = emitter();
        out.reasoningDelta("推理");
        out.isReasoningEnded();
        out.toolStart(first);
        out.toolStart(second);
        emitText(out, "最终尾段");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        ReflectionTestUtils.setField(out, "frames", archiveWithoutTail());
        ReflectionTestUtils.setField(out, "archivedTranscriptTimeline", List.of());
        ReflectionTestUtils.setField(out, "archivedTranscriptGeneration", -1L);
        dedupeAppends();

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isTrue();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.persisted.stream().filter(entry -> "assistant".equals(entry.kind()))
                .map(TranscriptEntry::text).reduce("", String::concat)).isEqualTo("最终尾段");

        Object again = recover(snapshot);

        assertThat(historyComplete(again)).isTrue();
        assertThat(this.appendCalls).isEqualTo(1);
        assertThat(this.persisted).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
    }

    @Test
    void recoveryRejectsLocalTrailingAssistantWhenFinalTextDoesNotMatch() {
        PendingToolCall first = pending("tool-1");
        PendingToolCall second = pending("tool-2");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(first, second));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(first, second));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"), toolCall("tool-2")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "推理"))
                .build();
        List<Message> history = List.of(new UserMessage("问"), tools, response("tool-1"),
                response("tool-2"));
        RunSnapshot snapshot = snapshot(history, "最终尾段X");
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        SseChatEmitter out = emitter();
        out.reasoningDelta("推理");
        out.isReasoningEnded();
        out.toolStart(first);
        out.toolStart(second);
        emitText(out, "最终尾段");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        ReflectionTestUtils.setField(out, "frames", archiveWithoutTail());
        ReflectionTestUtils.setField(out, "archivedTranscriptTimeline", List.of());
        ReflectionTestUtils.setField(out, "archivedTranscriptGeneration", -1L);

        Object result = recover(snapshot);

        assertThat(historyComplete(result)).isFalse();
        assertThat(this.appendCalls).isZero();
        assertThat(this.persisted).isEmpty();
    }

    @Test
    void successTerminalWriteFlushesReasoningTailBeforeHistory() {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        String reasoningPrefix = "推".repeat(366);
        String reasoningTail = "理".repeat(32);
        String reasoning = reasoningPrefix + reasoningTail;
        String text = "答".repeat(205);
        AssistantMessage toolAssistant = AssistantMessage.builder().content(text)
                .toolCalls(List.of(toolCall("tool-1")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, reasoning))
                .build();
        List<Message> history = List.of(new UserMessage("问"), toolAssistant, response("tool-1"));
        RunSnapshot snapshot = snapshot(history, text);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        RunRegistry registry = TestRunRegistryFactory.create(this.store, new AiProperties(), this.frames);
        SseChatEmitter old;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            old = registry.of(RUN_ID);
        }
        for (String chunk : reasoningChunks(reasoningPrefix, 64)) {
            old.reasoningDelta(chunk);
        }
        old.suspended(List.of(pending), "state", "pending", "test");
        old.delta(text);
        old.reasoningDelta(reasoningTail);

        long boundariesBefore = boundaryFrameCount();
        int framesBefore = this.frames.readFrom(RUN_ID, 0L, 0).size();
        SseChatEmitter current;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            registry.close(RUN_ID);
            current = registry.of(RUN_ID);
        }

        assertThat(current).as("close 后 current 必须是新 emitter").isNotSameAs(old);
        List<Map<String, Object>> framesAfterClose = this.frames.readFrom(RUN_ID, 0L, 0);

        this.chatService = service(this.store, registry);
        List<int[]> appendLengths = new ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            this.appendCalls++;
            int[] archive = deltaLengths(this.frames.readFrom(RUN_ID, 0L, 0));
            appendLengths.add(new int[]{archive[0], archive[1]});
            java.util.Map<String, TranscriptEntry> byId = new java.util.LinkedHashMap<>();
            for (TranscriptEntry entry : this.persisted) {
                byId.put(entry.entryId(), entry);
            }
            for (TranscriptEntry entry : (List<TranscriptEntry>) invocation.getArgument(3)) {
                byId.put(entry.entryId(), entry);
            }
            this.persisted.clear();
            this.persisted.addAll(byId.values());
            return true;
        }).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());

        Object result = recordTerminal(history);

        assertThat(this.appendCalls).as("close 已补思考尾段后终态写历史必须 append 一次").isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(result, "errorCode")).isNull();
        assertThat(framesAfterClose).hasSize(framesBefore + 1);
        Map<String, Object> flushed = framesAfterClose.getLast();
        assertThat(flushed).containsEntry("type", "delta").containsEntry("kind", "reasoning");
        assertThat((String) flushed.get("text")).hasSize(32);
        assertThat(boundaryFrameCount()).as("close 的 flush 不得新增段边界").isEqualTo(boundariesBefore);
        assertThat(deltaLengths(framesAfterClose)).as("共享归档已含完整 reasoning 与正文")
                .containsExactly(398, 205);
        assertThat(current.archivedTranscriptFullText()).isEqualTo(text);
        assertThat(appendLengths).singleElement().satisfies(lengths -> {
            assertThat(lengths[0]).as("append 时归档 reasoning 已含尾段").isEqualTo(398);
            assertThat(lengths[1]).as("append 时归档正文完整").isEqualTo(205);
        });
        TranscriptEntry assistant = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()))
                .findFirst().orElseThrow();
        assertThat(assistant.reasoning()).isEqualTo(reasoning);
        assertThat(assistant.text()).isEqualTo(text);
    }

    private long boundaryFrameCount() {
        return this.frames.readFrom(RUN_ID, 0L, 0).stream()
                .filter(frame -> "message_start".equals(frame.get("type")) || "message_end".equals(frame.get("type")))
                .count();
    }

    private static int[] deltaLengths(List<Map<String, Object>> frames) {
        int reasoning = 0;
        int text = 0;
        for (Map<String, Object> frame : frames) {
            if ("delta".equals(frame.get("type")) && frame.get("text") instanceof String value) {
                if ("reasoning".equals(frame.get("kind"))) {
                    reasoning += value.length();
                } else {
                    text += value.length();
                }
            }
        }
        return new int[]{reasoning, text};
    }

    private Object recordTerminal(List<Message> history) {
        return ReflectionTestUtils.invokeMethod(this.chatService, "recordTerminalTranscript", RUN_ID,
                "s-transcript-recovery", history);
    }

    private void dedupeAppends() {
        org.mockito.Mockito.doAnswer(invocation -> {
            this.appendCalls++;
            java.util.Map<String, TranscriptEntry> byId = new java.util.LinkedHashMap<>();
            for (TranscriptEntry entry : this.persisted) {
                byId.put(entry.entryId(), entry);
            }
            for (TranscriptEntry entry : (List<TranscriptEntry>) invocation.getArgument(3)) {
                byId.put(entry.entryId(), entry);
            }
            this.persisted.clear();
            this.persisted.addAll(byId.values());
            return true;
        }).when(this.transcript).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
    }

    private void seedArchiveFrames(List<Map<String, Object>> segments) {
        long seq = 1L;
        this.frames.seed(RUN_ID, transcriptFrame(seq++, "start", Map.of("sessionId", "s-transcript-recovery")));
        for (Map<String, Object> segment : segments) {
            if (segment.containsKey("toolCallId")) {
                Map<String, Object> toolCallId = Map.of("toolCallId", segment.get("toolCallId"));
                this.frames.seed(RUN_ID, transcriptFrame(seq++, "tool_start", toolCallId));
                this.frames.seed(RUN_ID, transcriptFrame(seq++, "tool_result", toolCallId));
                continue;
            }
            Map<String, Object> delta = new java.util.LinkedHashMap<>(segment);
            delta.put("messageId", "assistant-" + RUN_ID);
            this.frames.seed(RUN_ID, transcriptFrame(seq++, "delta", delta));
        }
        this.frames.seed(RUN_ID, transcriptFrame(seq++, "error",
                Map.of("code", ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "message", "incomplete")));
    }

    private List<String> plainAssistantTexts() {
        return this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && entry.toolCalls().isEmpty())
                .map(TranscriptEntry::text)
                .toList();
    }

    private void assertRecoveryStage(String stage) {
        assertThat(this.recoveryLogs.list).map(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.contains("stage=" + stage));
    }

    private InMemoryFrameStore archiveWithoutTail() {
        InMemoryFrameStore archive = new InMemoryFrameStore();
        long seq = 1L;
        archive.seed(RUN_ID, transcriptFrame(seq++, "start", Map.of("sessionId", "s-transcript-recovery")));
        archive.seed(RUN_ID, transcriptFrame(seq++, "message_start",
                Map.of("kind", "reasoning", "messageId", "assistant-" + RUN_ID)));
        archive.seed(RUN_ID, transcriptFrame(seq++, "delta",
                Map.of("kind", "reasoning", "text", "推理", "messageId", "assistant-" + RUN_ID)));
        archive.seed(RUN_ID, transcriptFrame(seq++, "message_end", Map.of("kind", "reasoning", "chars", 2)));
        archive.seed(RUN_ID, transcriptFrame(seq++, "tool_start", Map.of("toolCallId", "tool-1")));
        archive.seed(RUN_ID, transcriptFrame(seq++, "tool_start", Map.of("toolCallId", "tool-2")));
        archive.seed(RUN_ID, transcriptFrame(seq++, "error",
                Map.of("code", ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "message", "incomplete")));
        return archive;
    }

    private static Map<String, Object> transcriptFrame(long seq, String type) {
        return transcriptFrame(seq, type, Map.of());
    }

    private static Map<String, Object> transcriptFrame(long seq, String type, Map<String, Object> extra) {
        Map<String, Object> frame = new java.util.LinkedHashMap<>();
        frame.put("seq", seq);
        frame.put("type", type);
        frame.put("atMs", seq);
        frame.put("runId", RUN_ID);
        frame.putAll(extra);
        return frame;
    }

    private static List<String> reasoningChunks(String text, int parts) {
        List<String> chunks = new ArrayList<>(parts);
        int base = text.length() / parts;
        int remainder = text.length() % parts;
        int offset = 0;
        for (int i = 0; i < parts; i++) {
            int size = base + (i < remainder ? 1 : 0);
            chunks.add(text.substring(offset, offset + size));
            offset += size;
        }
        return chunks;
    }

    private static PendingToolCall pendingCall(String id, String name, String kind) {
        PendingToolCall pending = pending(id);
        pending.setName(name);
        pending.setKind(kind);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome("ok");
        pending.setResultText("ok");
        return pending;
    }

    private Object recoverInternalRejection(String name, String code) {
        PendingToolCall rejected = new PendingToolCall() {
            public boolean isTranscriptSegmentRequired() {
                return false;
            }
        };
        rejected.setToolCallId("internal-1");
        rejected.setName(name);
        rejected.setKind(PendingToolCall.KIND_FRONTEND);
        rejected.setCode(code);
        rejected.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
        rejected.setOutcome("rejected");
        rejected.setResultText("internal rejection");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(rejected));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(rejected));
        SseChatEmitter out = emitter();
        emitText(out, "最终正文");
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        return recover(internalRejectionSnapshot(name, code));
    }

    private RunSnapshot internalRejectionSnapshot(String name, String code) {
        AssistantMessage tools = AssistantMessage.builder().content("最终正文")
                .toolCalls(List.of(new AssistantMessage.ToolCall("internal-1", "function", name, "{}"))).build();
        ToolResponseMessage response = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("internal-1", name, code))).build();
        return snapshot(List.of(new UserMessage("问"), tools, response), "最终正文");
    }

    private void assertInternalRejectionEntries(String name) {
        List<TranscriptEntry> assistants = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty()).toList();
        assertThat(assistants).hasSize(1);
        TranscriptEntry assistant = assistants.getFirst();
        assertThat(assistant.text()).isEqualTo("最终正文");
        assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id).containsExactly("internal-1");
        assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::name).containsExactly(name);
        assertThat(assistant.segments()).isEmpty();
        assertThat(assistant.toolCallStates()).containsKey("internal-1");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) assistant.toolCallStates().get("internal-1");
        assertThat(state).containsEntry("transcriptSegmentRequired", false);
        assertThat(this.persisted).filteredOn(entry -> "tool".equals(entry.kind()))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.toolCallId()).isEqualTo("internal-1");
                    assertThat(entry.segments()).isEmpty();
                });
    }

    private void assertToolEntryContent(String toolCallId, String expectedText) {
        assertThat(this.persisted).filteredOn(entry -> "assistant".equals(entry.kind())
                        && entry.entryId().equals(RUN_ID + ":assistant:" + toolCallId))
                .singleElement().satisfies(entry -> {
                    assertThat(entry.text()).isEqualTo(expectedText);
                    assertThat(entry.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
                            .containsExactly(toolCallId);
                    assertThat(entry.segments()).filteredOn(segment -> "tool".equals(segment.kind()))
                            .extracting(TranscriptEntry.SegmentView::toolCallId).containsExactly(toolCallId);
                });
    }

    private static PendingToolCall rejectedWithVisibleSegment(String id, String name, String code) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(id);
        pending.setName(name);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setCode(code);
        pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
        pending.setOutcome("rejected");
        pending.setResultText("visible rejection");
        return pending;
    }

    private Object recoverFollowingAssistant(String text, String reasoning, boolean correctionActive) {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content("")
                .toolCalls(List.of(toolCall("tool-1"))).build();
        AssistantMessage plain = AssistantMessage.builder().content(text)
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, reasoning,
                        TranscriptEntries.TRANSCRIPT_TEXT_ID_KEY, "following-plain"))
                .build();
        SseChatEmitter out = emitter();
        out.toolStart(pending);
        out.reasoningDelta(reasoning);
        out.isReasoningEnded();
        if (!text.isEmpty()) {
            emitText(out, text);
        }
        out.error(ErrorCodes.AI_TRANSCRIPT_INCOMPLETE, "incomplete");
        RunSnapshot snapshot = snapshot(List.of(new UserMessage("问"), tools, response("tool-1"), plain), text);
        if (correctionActive) {
            snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
                    Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀")).toMap());
        }
        return recover(snapshot);
    }

    private void assertFollowingAssistantIsIndependent(Object result, String text, String reasoning) {
        assertThat(historyComplete(result)).isTrue();
        List<TranscriptEntry> assistants = this.persisted.stream()
                .filter(entry -> "assistant".equals(entry.kind())).toList();
        assertThat(assistants).hasSize(2);
        TranscriptEntry tool = assistants.stream().filter(entry -> !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(tool.text()).isEmpty();
        assertThat(tool.reasoning()).isEmpty();
        TranscriptEntry plain = assistants.stream().filter(entry -> entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(plain.text()).isEqualTo(text);
        assertThat(plain.reasoning()).isEqualTo(reasoning);
        assertThat(plain.entryId()).endsWith("following-plain");
    }

    private static TranscriptEntry withToolCalls(TranscriptEntry entry,
                                                 List<TranscriptEntry.ToolCallView> toolCalls) {
        return new TranscriptEntry(entry.entryId(), entry.kind(), entry.runId(), entry.turnStartedAtMs(), entry.atMs(),
                entry.text(), entry.reasoning(), entry.stopped(), entry.truncated(), toolCalls, entry.toolCallStates(),
                entry.toolCallId(), entry.name(), entry.kind2(), entry.status(), entry.result(), entry.code(),
                entry.toolTruncated(), entry.toolStrategy(), entry.toolOriginalChars(), entry.toolReturnedChars(),
                entry.errorCode(), entry.errorMessage(), entry.outcome(), entry.errorCardKey(), entry.unconfirmed(),
                entry.segments());
    }

    private PersistedTimelineFixture persistedTimelineFixture() {
        return persistedTimelineFixture("工具正文", "早期推理");
    }

    private PersistedTimelineFixture persistedTimelineFixture(String text, String reasoning) {
        PendingToolCall pending = pending("tool-1");
        when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending));
        when(this.store.pendings(RUN_ID)).thenReturn(List.of(pending));
        AssistantMessage tools = AssistantMessage.builder().content(text)
                .toolCalls(List.of(toolCall("tool-1")))
                .properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, reasoning))
                .build();
        List<Message> history = List.of(new UserMessage("问"), tools, response("tool-1"));
        RunSnapshot snapshot = snapshot(history, text);
        SseChatEmitter out = emitter();
        out.reasoningDelta(reasoning);
        if (text.isEmpty()) {
            out.isReasoningEnded();
        } else {
            emitText(out, text);
        }
        out.toolStart(pending);
        List<TranscriptEntry> initial = ReflectionTestUtils.invokeMethod(this.chatService, "buildTerminalEntries",
                RUN_ID, snapshot, history, true);
        List<TranscriptEntry> populated = completeTerminalTimeline(snapshot, initial);
        assertThat(populated).isNotNull();
        TranscriptEntry persistedAssistant = populated.stream()
                .filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .findFirst().orElseThrow();
        assertThat(persistedAssistant.segments()).isNotEmpty();
        this.persisted.add(persistedAssistant);
        List<TranscriptEntry> fresh = ReflectionTestUtils.invokeMethod(this.chatService, "buildTerminalEntries",
                RUN_ID, snapshot, history, true);
        ReflectionTestUtils.setField(out, "transcriptTimeline", new ArrayList<>());
        ReflectionTestUtils.setField(out, "archivedTranscriptTimeline", List.of());
        ReflectionTestUtils.setField(out, "archivedTranscriptGeneration", -1L);
        FrameStore truncated = mock(FrameStore.class);
        when(truncated.readFromWithStatus(anyString(), any(Long.class), any(Integer.class)))
                .thenReturn(new FrameStore.ReadResult(List.of(), false, true, 0L, 0L));
        ReflectionTestUtils.setField(out, "frames", truncated);
        return new PersistedTimelineFixture(snapshot, fresh, persistedAssistant);
    }

    private List<TranscriptEntry> completeTerminalTimeline(RunSnapshot snapshot, List<TranscriptEntry> entries) {
        return ReflectionTestUtils.invokeMethod(this.chatService, "completeTimeline", RUN_ID, snapshot, entries,
                true, false);
    }

    private record PersistedTimelineFixture(RunSnapshot snapshot, List<TranscriptEntry> freshEntries,
                                            TranscriptEntry persistedAssistant) {
    }

    private Object recover(RunSnapshot snapshot) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            return ReflectionTestUtils.invokeMethod(this.chatService, "recoverTerminalTranscript", snapshot);
        }
    }

    private static boolean historyComplete(Object result) {
        return Boolean.TRUE.equals(ReflectionTestUtils.getField(result, "historyComplete"));
    }

    private RunSnapshot snapshot(List<Message> history, String finalText) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("s-transcript-recovery");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.DONE);
        snapshot.setRequestText("问");
        snapshot.setFinalText(finalText);
        snapshot.setMessageJson(new MessageJsonCodec().serializeAll(history));
        snapshot.setCreatedAtMs(2L);
        snapshot.setTurnStartedAtMs(1L);
        return snapshot;
    }

    private SseChatEmitter emitter() {
        return emitter(this.frames);
    }

    private SseChatEmitter emitter(FrameStore frameStore) {
        SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, frameStore, Runnable::run,
                AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
                com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null,
                new com.example.configmgr.ai.tool.ToolResultLimiter(new AiProperties()));
        ReflectionTestUtils.setField(out, "deliveryIdentity", new com.example.configmgr.ai.tenant.TenantUser(1L, 101L));
        when(this.registry.find(RUN_ID)).thenReturn(out);
        when(this.registry.of(RUN_ID)).thenReturn(out);
        return out;
    }

    private ResilientChatService service(RunStore runStore, RunRegistry runRegistry) {
        AiProperties properties = new AiProperties();
        ResilientChatService service = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
                new MessageJsonCodec(), runStore, runRegistry, mock(ToolRegistry.class),
                mock(ContextBuilder.class), mock(AiSessionService.class), properties, mock(CancellationRegistry.class),
                mock(ToolActivityBeacon.class), null);
        ReflectionTestUtils.setField(service, "transcript", this.transcript);
        return service;
    }

    private static AssistantMessage assistant(String text, String entryId) {
        return AssistantMessage.builder().content(text)
                .properties(Map.of(TranscriptEntries.TRANSCRIPT_TEXT_ID_KEY, entryId)).build();
    }

    private static AssistantMessage.ToolCall toolCall(String id) {
        return new AssistantMessage.ToolCall(id, "function", AiToolNames.CREATE_TASK, "{}");
    }

    private static ToolResponseMessage response(String id) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(id, AiToolNames.CREATE_TASK, "ok"))).build();
    }

    private static ToolResponseMessage response(String id, String name) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(id, name, "ok"))).build();
    }

    private static PendingToolCall pending(String id) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(id);
        pending.setName(AiToolNames.CREATE_TASK);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private static void emitText(SseChatEmitter out, String text) {
        out.isTextStarted();
        out.delta(text);
        out.isTextEnded(text.length());
    }
}
