package com.example.configmgr.ai.context;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelCallPreparerTest {

    private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");
    private static final String SESSION = "1001";
    private static final String RUN = "run-1";
    private static final String FIVE_SECTIONS = "目标与约束\n已完成动作\n未完成与 pending\n关键事实与数字\n下一步建议";

    private final AiProperties properties = new AiProperties();
    private ConversationFactStore factStore;
    private ContextSummaryClient summaryClient;
    private LeaseService leaseService;
    private RunStore runStore;
    private ModelCallPreparer preparer;
    private AtomicReference<SummaryView> activeSummary;
    private AtomicReference<Long> epoch;
    private List<TurnFact> turns;
    private LeaseService.Lease lease;
    private ClaimToken executionClaim;
    private ProviderRuntime runtime;
    private ToolCallback callback;
    private OpenAiChatOptions requestOptions;

    @BeforeEach
    void setUp() {
        this.properties.getContext().setQ(1.0d);
        this.properties.getContext().setH(0.0d);
        this.properties.getContext().setM(10);
        this.properties.getContext().setCacheReadMultiplier(0.1d);
        this.properties.getContext().setCacheWriteMultiplier(1.0d);
        this.properties.getContext().setSummaryOutputPriceRatio(4.0d);
        this.properties.getContext().setFixedCost(0.0d);
        this.properties.getContext().setCostPriceSource("audit-test-price-source 2026-12-14");
        this.factStore = mock(ConversationFactStore.class);
        this.summaryClient = mock(ContextSummaryClient.class);
        this.leaseService = mock(LeaseService.class);
        this.runStore = mock(RunStore.class);
        this.activeSummary = new AtomicReference<>();
        this.epoch = new AtomicReference<>(3L);
        this.turns = new ArrayList<>();
        this.executionClaim = new ClaimToken("claim-owner", 2L, Instant.now().plusSeconds(60));
        this.callback = mock(ToolCallback.class);
        when(this.callback.getToolDefinition()).thenReturn(new DefaultToolDefinition("tool-a", "desc-a", "{\"type\":\"object\"}"));
        this.requestOptions = OpenAiChatOptions.builder().model("model-a").temperature(0.2d).topP(0.3d)
                .maxTokens(8_192).reasoningEffort("high").extraBody(Map.of("thinking", "x")).build();
        this.requestOptions.setToolCallbacks(List.of(this.callback));
        this.runtime = new ProviderRuntime(1L, "test", "model-a", "http://localhost", "/chat/completions", "rk",
                this.requestOptions, null, null, null);
        this.preparer = new ModelCallPreparer(this.factStore, new ProjectionBuilder(),
                new ContextBuilder(mock(TaskService.class)),
                new ContextLimitResolver((providerId, modelId) -> 100_000), this.summaryClient,
                this.leaseService, this.runStore, new BudgetPolicy(), this.properties);
        when(this.factStore.load(SESSION)).thenAnswer(invocation -> snapshot());
        when(this.factStore.listPending(SESSION)).thenReturn(List.of());
        when(this.factStore.findArtifactRefs(eq(SESSION), any())).thenReturn(Map.of());
        when(this.factStore.publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    SummaryView view = invocation.getArgument(1);
                    this.activeSummary.set(view);
                    this.epoch.set(this.epoch.get() + 1L);
                    return new ConversationFactStore.SummaryPublishResult(this.epoch.get(), view.version(), false);
                });
        when(this.runStore.tryConsumeAutoCompactionAttempt(eq(RUN), any())).thenReturn(true);
        when(this.runStore.tryConsumeOverflowCompactionAttempt(eq(RUN), any())).thenReturn(true);
        this.lease = new LeaseService.Lease(ConversationFactStore.compactionLeaseKey(SESSION), 7L, "lease-owner", true);
        when(this.leaseService.acquireFenced(anyString(), anyString(), any(), anyString()))
                .thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED, this.lease, true));
        when(this.leaseService.authority(this.lease.key(), this.lease.owner()))
                .thenReturn(LeaseService.LeaseAuthority.HELD);
        when(this.leaseService.release(this.lease)).thenReturn(true);
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenReturn(new SummaryResult(FIVE_SECTIONS, "model-a", 120L, 40L, 0L, false, "OK"));
    }

    private ConversationSnapshot snapshot() {
        return new ConversationSnapshot(SESSION, 1L, 101L, T0, T0, T0.plusSeconds(86400), "ACTIVE", 1,
                this.epoch.get(), List.copyOf(this.turns), this.activeSummary.get(), List.of(), false);
    }

    private static TurnFact turn(long seq, String text, String reasoning) {
        return new TurnFact("turn-" + seq, seq, 2L, null, T0, "DONE",
                List.of(new MessageFact("m-" + seq, 1L, "assistant", "FINAL",
                        List.of(new PartFact("p-" + seq, 1, "text", text)),
                        reasoning == null ? Map.of() : Map.of("reasoningContent", reasoning))));
    }

    private static TurnFact toolTurn(long seq, String callId, String modelId, String text, String reasoning,
                                     String resultPayload) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (reasoning != null) {
            metadata.put("reasoningContent", reasoning);
        }
        metadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId);
        List<PartFact> callParts = new ArrayList<>();
        if (text != null) {
            callParts.add(new PartFact("p-" + seq + "-text", 1, "text", text));
        }
        callParts.add(new PartFact(callId, callParts.size() + 1, "tool_call", "tool-a\u0000{\"x\":1}"));
        return new TurnFact("turn-" + seq, seq, 2L, null, T0, "DONE", List.of(
                new MessageFact("m-" + seq + "-call", 1L, "assistant", "FINAL", callParts, metadata),
                new MessageFact("m-" + seq + "-tool", 2L, "tool", "FINAL",
                        List.of(new PartFact(callId, 1, "tool_result", resultPayload)),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelId))));
    }

    private void seedLargeTurns() {
        String big = "x".repeat(12_000);
        for (long seq = 1; seq <= 8; seq++) {
            this.turns.add(turn(seq, "TEXT-" + seq + "-" + big, "REASON-" + seq));
        }
    }

    private SummaryView activeSummary(String id, long version, long coveredSeq, String content) {
        ProjectionInput input = new ProjectionInput("STABLE-RULES", "TASK", List.of(), this.turns, List.of(),
                Set.of(), ToolSchemaSnapshot.empty(), null, this.turns);
        String hash = CompactionPlanner.coveredHash(input, coveredSeq);
        return new SummaryView(id, version, coveredSeq, hash, "model-a", "v1", SummaryView.ACTIVE,
                1L, 2L, T0, "AUTO", content);
    }

    private ModelCallPreparer.PrepareRequest request(BudgetPolicy.UsageAnchor anchor, boolean overflow,
                                                     String currentUserMessage) {
        return request(anchor, overflow, currentUserMessage, 0);
    }

    private ModelCallPreparer.PrepareRequest request(BudgetPolicy.UsageAnchor anchor, boolean overflow,
                                                     String currentUserMessage, int promptDeltaTokens) {
        return new ModelCallPreparer.PrepareRequest(RUN, SESSION, "STABLE-RULES", AiContext.empty(), this.runtime,
                List.of(this.callback), this.requestOptions, currentUserMessage, promptDeltaTokens, anchor,
                this.executionClaim, overflow);
    }

    private ConversationSnapshot snapshot(List<TurnFact> sourceTurns) {
        return new ConversationSnapshot(SESSION, 1L, 101L, T0, T0, T0.plusSeconds(86400), "ACTIVE", 1,
                this.epoch.get(), List.copyOf(sourceTurns), this.activeSummary.get(), List.of(), false);
    }

    @Test
    void prepareModelCallCompactsWithLeaseCoveringSummaryAndPublishThenReleases() {
        seedLargeTurns();
        AtomicBoolean leaseReleased = new AtomicBoolean(false);
        when(this.leaseService.release(this.lease)).thenAnswer(invocation -> {
            leaseReleased.set(true);
            return true;
        });
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class))).thenAnswer(invocation -> {
            assertThat(leaseReleased.get()).isFalse();
            return new SummaryResult(FIVE_SECTIONS, "model-a", 120L, 40L, 0L, false, "OK");
        });

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L, 0L, false), false, "hello"));

        assertThat(prepared.compacted()).isTrue();
        assertThat(prepared.compactionLevel()).isEqualTo("AUTO");
        assertThat(prepared.decision()).isNotNull();
        assertThat(prepared.decision().P()).isGreaterThan(0);
        assertThat(prepared.decision().T()).isEqualTo(Math.min(80_000, prepared.decision().B()));
        assertThat(prepared.decision().B()).isGreaterThan(0);
        assertThat(prepared.messages()).extracting(Message::getText)
                .contains("STABLE-RULES", FIVE_SECTIONS, "hello");
        assertThat(leaseReleased.get()).isTrue();
        assertThat(prepared.messages()).extracting(message -> message.getMetadata().get("reasoningContent"))
                .contains("REASON-1", "REASON-2", "REASON-3", "REASON-4", "REASON-5", "REASON-6", "REASON-7", "REASON-8");
        InOrder order = inOrder(this.leaseService, this.summaryClient, this.factStore);
        order.verify(this.leaseService).acquireFenced(anyString(), anyString(), any(), anyString());
        order.verify(this.summaryClient).summarize(any(SummaryRequest.class), any(ProviderRuntime.class));
        order.verify(this.factStore).publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any());
        verify(this.leaseService).stopDriving(this.lease.key(), this.lease.owner());
        verify(this.leaseService).release(this.lease);
        verify(this.runStore).tryConsumeAutoCompactionAttempt(eq(RUN), eq(this.executionClaim));
        verify(this.runStore, never()).tryConsumeOverflowCompactionAttempt(anyString(), any());
    }

    @Test
    void summaryRequestShapeReusesStableSystemToolsOptionsAndOnlyNewDelta() {
        TurnFact t1 = turn(1, "OLD-CANONICAL-" + "x".repeat(40_000), "OLD-R");
        TurnFact t2 = turn(2, "NEW-CANONICAL-" + "x".repeat(40_000), "NEW-R");
        TurnFact t3 = turn(3, "LATEST-" + "x".repeat(80_000), "LATEST-R");
        this.turns.addAll(List.of(t1, t2, t3));
        String hash = CompactionPlanner.coveredHash(new ProjectionInput("STABLE-RULES", "TASK", List.of(),
                List.of(t1), List.of(), Set.of(), ToolSchemaSnapshot.empty(), null, List.of(t1)), 1L);
        this.activeSummary.set(new SummaryView("s1", 1L, 1L, hash, "model-a", "v1", SummaryView.ACTIVE,
                1L, 1L, T0, "AUTO", "OLD-ACTIVE-SUMMARY"));
        this.epoch.set(4L);
        AtomicReference<SummaryRequest> captured = new AtomicReference<>();
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenAnswer(invocation -> {
                    captured.set(invocation.getArgument(0));
                    return new SummaryResult(FIVE_SECTIONS, "model-a", 50L, 20L, 0L, false, "OK");
                });

        this.preparer.prepareModelCall(request(new BudgetPolicy.UsageAnchor(85_000L), false, null));

        SummaryRequest summaryRequest = captured.get();
        assertThat(summaryRequest).isNotNull();
        assertThat(summaryRequest.systemRules()).isEqualTo("STABLE-RULES");
        assertThat(summaryRequest.tools().model()).isEqualTo("model-a");
        assertThat(summaryRequest.tools().temperature()).isEqualTo(0.2d);
        assertThat(summaryRequest.tools().topP()).isEqualTo(0.3d);
        assertThat(summaryRequest.tools().maxTokens()).isEqualTo(8_192);
        assertThat(summaryRequest.tools().extraBody()).containsEntry("thinking", "x");
        assertThat(summaryRequest.tools().reasoningEffort()).isEqualTo("high");
        assertThat(summaryRequest.tools().callbacks()).containsExactly(this.callback);
        assertThat(summaryRequest.tools().names()).containsExactly("tool-a");
        assertThat(summaryRequest.previousSummary()).isEqualTo("OLD-ACTIVE-SUMMARY");
        assertThat(summaryRequest.deltaSegments().toString())
                .contains("NEW-CANONICAL-")
                .doesNotContain("OLD-CANONICAL-", "NEW-R", "LATEST-");
        assertThat(summaryRequest.tailInstruction()).contains("目标与约束", "已完成动作", "未完成与 pending",
                "关键事实与数字", "下一步建议");
        verify(this.factStore).publishSummary(eq(SESSION), any(), eq(1L), eq(4L), any());
    }

    @Test
    void summaryFailureKeepsOldActiveAndReleasesLeaseWithoutPublish() {
        seedLargeTurns();
        this.activeSummary.set(activeSummary("old", 1L, 1L, "OLD-SUMMARY"));
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenThrow(new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "timeout"));

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L, 0L, false), false, null));

        assertThat(prepared.compacted()).isFalse();
        assertThat(prepared.reason()).isEqualTo("SUMMARY_FAILED");
        assertThat(this.activeSummary.get().summaryId()).isEqualTo("old");
        verify(this.factStore, never()).publishSummary(anyString(), any(), anyLong(), anyLong(), any());
        verify(this.leaseService).release(this.lease);
    }

    @Test
    void invalidFiveSectionSummaryFailsWithoutPublishingAndKeepsOldActive() {
        seedLargeTurns();
        this.activeSummary.set(activeSummary("old", 1L, 1L, "OLD-SUMMARY"));
        ChatModel model = mock(ChatModel.class);
        AssistantMessage bad = AssistantMessage.builder()
                .content("目标与约束：A\n已完成动作：B").build();
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(
                List.of(new Generation(bad, ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().model("model-a").build()));
        this.runtime = new ProviderRuntime(1L, "test", "model-a", "http://localhost", "/chat/completions", "rk",
                this.requestOptions, null, model, null);
        ContextSummaryClient realClient = new ContextSummaryClient(this.properties, Runnable::run);
        ModelCallPreparer realPreparer = new ModelCallPreparer(this.factStore, new ProjectionBuilder(),
                new ContextBuilder(mock(TaskService.class)),
                new ContextLimitResolver((providerId, modelId) -> 100_000), realClient,
                this.leaseService, this.runStore, new BudgetPolicy(), this.properties);
        try {
            ModelCallPreparer.PreparedModelCall prepared = realPreparer.prepareModelCall(
                    request(new BudgetPolicy.UsageAnchor(85_000L, 0L, false), false, null));

            assertThat(prepared.compacted()).isFalse();
            assertThat(prepared.reason()).isEqualTo("SUMMARY_FAILED");
            assertThat(this.activeSummary.get().summaryId()).isEqualTo("old");
            verify(this.factStore, never()).publishSummary(anyString(), any(), anyLong(), anyLong(), any());
            verify(this.leaseService).release(this.lease);
        } finally {
            realClient.close();
        }
    }

    @Test
    void leaseLostOrStalePublishKeepsOldViewAndReleasesLease() {
        seedLargeTurns();
        this.activeSummary.set(activeSummary("old", 1L, 1L, "OLD-SUMMARY"));
        when(this.leaseService.authority(this.lease.key(), this.lease.owner()))
                .thenReturn(LeaseService.LeaseAuthority.LOST);
        ModelCallPreparer.PreparedModelCall lost = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(lost.reason()).isEqualTo("LEASE_LOST");
        verify(this.factStore, never()).publishSummary(anyString(), any(), anyLong(), anyLong(), any());
        verify(this.leaseService).release(this.lease);

        when(this.leaseService.authority(this.lease.key(), this.lease.owner()))
                .thenReturn(LeaseService.LeaseAuthority.HELD);
        when(this.factStore.publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any()))
                .thenThrow(com.example.configmgr.ai.fact.FactAccessException.staleEpoch());
        ModelCallPreparer.PreparedModelCall publishFailed = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(publishFailed.reason()).isEqualTo("PUBLISH_FAILED");
        assertThat(this.activeSummary.get().summaryId()).isEqualTo("old");
    }

    @Test
    void notWorthNoAnchorMissingPriceOrLeaseSkippedMakesZeroSummaryCalls() {
        seedLargeTurns();
        ModelCallPreparer.PreparedModelCall noAnchor = this.preparer.prepareModelCall(request(null, false, null));
        assertThat(noAnchor.reason()).isEqualTo(CompactionPlanner.REASON_RECALIBRATION_REQUIRED);
        verify(this.summaryClient, never()).summarize(any(), any());
        verify(this.leaseService, never()).acquireFenced(anyString(), anyString(), any(), anyString());

        this.properties.getContext().setCostPriceSource("");
        ModelCallPreparer.PreparedModelCall noPrice = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(noPrice.reason()).isEqualTo(CompactionPlanner.REASON_RECALIBRATION_REQUIRED);
        verify(this.summaryClient, never()).summarize(any(), any());

        this.properties.getContext().setCostPriceSource("source");
        this.properties.getContext().setFixedCost(999_999_999d);
        ModelCallPreparer.PreparedModelCall notWorth = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(notWorth.reason()).isEqualTo(CompactionPlanner.REASON_NOT_WORTH);
        verify(this.summaryClient, never()).summarize(any(), any());
        verify(this.leaseService, never()).acquireFenced(anyString(), anyString(), any(), anyString());
    }

    @Test
    void notWorthNormalPromptAboveThresholdDoesNotMinimizeWithoutRealOverflow() {
        seedLargeTurns();
        this.properties.getContext().setFixedCost(999_999_999d);

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(90_000L), false, null));

        assertThat(prepared.compacted()).isFalse();
        assertThat(prepared.reason()).isEqualTo(CompactionPlanner.REASON_NOT_WORTH);
        assertThat(prepared.compactionLevel()).isEqualTo("none");
        assertThat(prepared.messages()).extracting(Message::getText)
                .anyMatch(text -> text.contains("TEXT-1-"))
                .anyMatch(text -> text.contains("TEXT-4-"))
                .noneMatch(text -> text.contains("[summary-covered]"));
        verify(this.summaryClient, never()).summarize(any(), any());
    }

    @Test
    void leaseNotAcquiredAttemptExhaustedAndClaimMissingSkipSummaryAndReleaseLease() {
        seedLargeTurns();
        when(this.leaseService.acquireFenced(anyString(), anyString(), any(), anyString()))
                .thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.HELD_ELSEWHERE, null, false));
        ModelCallPreparer.PreparedModelCall skipped = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(skipped.reason()).isEqualTo("LEASE_NOT_ACQUIRED");
        verify(this.summaryClient, never()).summarize(any(), any());

        when(this.leaseService.acquireFenced(anyString(), anyString(), any(), anyString()))
                .thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED, this.lease, true));
        when(this.runStore.tryConsumeAutoCompactionAttempt(eq(RUN), any())).thenReturn(false);
        ModelCallPreparer.PreparedModelCall exhausted = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));
        assertThat(exhausted.reason()).isEqualTo("ATTEMPT_EXHAUSTED");
        verify(this.summaryClient, never()).summarize(any(), any());
        verify(this.leaseService).release(this.lease);

        when(this.runStore.tryConsumeAutoCompactionAttempt(eq(RUN), any())).thenReturn(true);
        ModelCallPreparer.PrepareRequest noClaim = new ModelCallPreparer.PrepareRequest(RUN, SESSION, "STABLE-RULES",
                AiContext.empty(), this.runtime, List.of(this.callback), this.requestOptions, null, 0,
                new BudgetPolicy.UsageAnchor(85_000L), null, false);
        ModelCallPreparer.PreparedModelCall missingClaim = this.preparer.prepareModelCall(noClaim);
        assertThat(missingClaim.reason()).isEqualTo("CLAIM_UNAVAILABLE");
        verify(this.summaryClient, never()).summarize(any(), any());
    }

    @Test
    void overflowAttemptUsesIndependentCounterAndMinimizesPreservingAllReasoning() {
        String huge = "h".repeat(100_000);
        this.turns.add(turn(1, "OLD-1-" + huge, "KEEP-REASONING-1"));
        this.turns.add(turn(2, "OLD-2-" + "h".repeat(50_000), "KEEP-REASONING-2"));
        this.turns.add(turn(3, "LATEST", "KEEP-REASONING-3"));
        this.properties.getContext().setFixedCost(999_999_999d);
        ModelCallPreparer overflowPreparer = new ModelCallPreparer(this.factStore, new ProjectionBuilder(),
                new ContextBuilder(mock(TaskService.class)),
                new ContextLimitResolver((providerId, modelId) -> 35_000), this.summaryClient,
                this.leaseService, this.runStore, new BudgetPolicy(), this.properties);

        ModelCallPreparer.PreparedModelCall prepared = overflowPreparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(33_000L), true, null));

        assertThat(prepared.compacted()).isTrue();
        assertThat(prepared.compactionLevel()).isEqualTo("OVERFLOW");
        assertThat(prepared.reason()).isEqualTo("OVERFLOW_MINIMIZED");
        assertThat(prepared.messages()).extracting(Message::getText)
                .anyMatch(text -> text.contains("[summary-covered]"));
        assertThat(prepared.messages()).extracting(message -> message.getMetadata().get("reasoningContent"))
                .contains("KEEP-REASONING-1", "KEEP-REASONING-2", "KEEP-REASONING-3");
        verify(this.runStore, never()).tryConsumeAutoCompactionAttempt(anyString(), any());
        verify(this.summaryClient, never()).summarize(any(), any());

        this.properties.getContext().setFixedCost(0.0d);
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenReturn(new SummaryResult(FIVE_SECTIONS, "model-a", 10L, 5L, 0L, false, "OK"));
        this.turns.clear();
        this.turns.add(turn(1, "A-" + "z".repeat(80_000), "R1"));
        this.turns.add(turn(2, "B-" + "z".repeat(80_000), "R2"));
        this.turns.add(turn(3, "C-" + "z".repeat(80_000), "R3"));
        this.turns.add(turn(4, "LATEST", "R4"));
        ModelCallPreparer.PreparedModelCall overflowSummary = overflowPreparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(33_000L), true, null));
        assertThat(overflowSummary.compactionLevel()).isEqualTo("OVERFLOW");
        verify(this.runStore).tryConsumeOverflowCompactionAttempt(eq(RUN), eq(this.executionClaim));
        verify(this.runStore, never()).tryConsumeAutoCompactionAttempt(anyString(), any());
    }

    @Test
    void finalRejectWhenReasoningAloneExceedsWindow() {
        this.turns.add(turn(1, "OLD", "R".repeat(200_000)));
        this.turns.add(turn(2, "LATEST", "SMALL"));
        ModelCallPreparer overflowPreparer = new ModelCallPreparer(this.factStore, new ProjectionBuilder(),
                new ContextBuilder(mock(TaskService.class)),
                new ContextLimitResolver((providerId, modelId) -> 30_000), this.summaryClient,
                this.leaseService, this.runStore, new BudgetPolicy(), this.properties);

        assertThatThrownBy(() -> overflowPreparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(28_000L), true, null)))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(ex -> assertThat(((StreamViolationException) ex).getCode())
                        .isEqualTo(ErrorCodes.CONTEXT_OVERFLOW));
    }

    @Test
    void summaryUsageAuditLogIsBoundedWhitelisted() {
        seedLargeTurns();
        Logger logger = (Logger) LoggerFactory.getLogger(ModelCallPreparer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                    .thenReturn(new SummaryResult(FIVE_SECTIONS, "model-a", 321L, 45L, 100L, true, "OK"));
            this.preparer.prepareModelCall(
                    request(new BudgetPolicy.UsageAnchor(85_000L, 1000L, true), false, null));
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("summary_call outcome=SUCCESS")
                        && message.contains("inputTokens=321") && message.contains("outputTokens=45")
                        && message.contains("cachedTokens=100") && message.contains("cacheHit=true")
                        && message.contains("q=") && message.contains("h=") && message.contains("m=10")
                        && message.contains("originallyCached=true"));
    }

    @Test
    void rejectsPostPublishNonPositiveBudgetEvenWhenEstimatedFitsWindow() {
        for (long seq = 1; seq <= 8; seq++) {
            String big = "x".repeat(12_000);
            this.turns.add(turn(seq, "TEXT-" + seq + "-" + big, "REASON-" + seq));
        }
        List<TurnFact> initialTurns = List.copyOf(this.turns);
        List<TurnFact> reloadedTurns = new ArrayList<>(initialTurns);
        String hugeReasoning = "R".repeat(56_000);
        assertThat(ContextEstimator.estimate(hugeReasoning)).isEqualTo(14_000);
        reloadedTurns.add(turn(9, "", hugeReasoning));
        AtomicInteger loads = new AtomicInteger();
        when(this.factStore.load(SESSION)).thenAnswer(invocation ->
                loads.getAndIncrement() == 0 ? snapshot(initialTurns) : snapshot(reloadedTurns));
        ModelCallPreparer tightPreparer = new ModelCallPreparer(this.factStore, new ProjectionBuilder(),
                new ContextBuilder(mock(TaskService.class)),
                new ContextLimitResolver((providerId, modelId) -> 30_000), this.summaryClient,
                this.leaseService, this.runStore, new BudgetPolicy(), this.properties);

        assertThat(14_000).isLessThanOrEqualTo(30_000 - BudgetConfigFactory.FROZEN_OUTPUT_RESERVE);
        assertThat(14_000 + BudgetConfigFactory.FROZEN_SAFE_TOKENS)
                .isGreaterThan(30_000 - BudgetConfigFactory.FROZEN_OUTPUT_RESERVE);
        assertThatThrownBy(() -> tightPreparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(20_000L), false, null)))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(ex -> assertThat(((StreamViolationException) ex).getCode())
                        .isEqualTo(ErrorCodes.CONTEXT_OVERFLOW));
        verify(this.factStore).publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any());
    }

    @Test
    void rejectsPostPublishPromptOverWindowWhenEstimatedFitsWindow() {
        seedLargeTurns();
        ModelCallPreparer.PrepareRequest largeDelta = request(new BudgetPolicy.UsageAnchor(50_000L), false, null,
                100_000);

        assertThatThrownBy(() -> this.preparer.prepareModelCall(largeDelta))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(ex -> assertThat(((StreamViolationException) ex).getCode())
                        .isEqualTo(ErrorCodes.CONTEXT_OVERFLOW));
        verify(this.factStore).publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any());
    }

    @Test
    void step1ShrinkRecalculatesPromptDeltaBeforeDecision() {
        this.turns.add(toolTurn(1L, "call-1", "model-1", null, null, "y".repeat(200_000)));
        this.turns.add(turn(2L, "LATEST", null));

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(1_000L), false, null, 0));

        assertThat(prepared.decision()).isNotNull();
        assertThat(prepared.decision().P()).isLessThanOrEqualTo(1_000);
        assertThat(prepared.messages()).extracting(Message::getText)
                .noneMatch(text -> text.contains("y".repeat(100)));
    }

    @Test
    void pendingCardStatusTextRemainsInBusinessPrefixAndNotToolMessage() {
        seedLargeTurns();
        List<PendingCard> cards = List.of(new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING));
        when(this.factStore.listPending(SESSION)).thenReturn(cards);
        AtomicReference<SummaryRequest> captured = new AtomicReference<>();
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenAnswer(invocation -> {
                    captured.set(invocation.getArgument(0));
                    return new SummaryResult(FIVE_SECTIONS, "model-a", 10L, 5L, 0L, false, "OK");
                });

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(85_000L), false, null));

        assertThat(captured.get().businessPrefix()).contains("[pending] card-1|CONFIRM|PENDING");
        assertThat(prepared.messages()).filteredOn(message -> "tool".equals(message.getMessageType().getValue()))
                .isEmpty();
    }

    @Test
    void postPublishPromptAboveThresholdEntersOverflowMinimizationEvenWithoutInitialOverflow() {
        seedLargeTurns();
        SummaryResult published = new SummaryResult(FIVE_SECTIONS, "model-a", 120L, 40L, 0L, false, "OK");
        when(this.summaryClient.summarize(any(SummaryRequest.class), any(ProviderRuntime.class)))
                .thenReturn(published);

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(90_000L), false, null));

        assertThat(prepared.compacted()).isTrue();
        assertThat(prepared.reason()).isEqualTo("OVERFLOW_MINIMIZED");
        assertThat(prepared.compactionLevel()).isEqualTo("OVERFLOW");
        assertThat(prepared.summaryResult()).isNotNull().isSameAs(published);
        assertThat(prepared.messages()).extracting(Message::getText)
                .noneMatch(text -> text.contains("TEXT-4-") || text.contains("TEXT-7-"));
        assertThat(prepared.messages()).extracting(Message::getText)
                .anyMatch(text -> text.contains("[summary-covered]"));
        assertThat(prepared.messages()).extracting(Message::getText)
                .anyMatch(text -> text.contains("TEXT-8-"));
        assertThat(prepared.messages()).extracting(message -> message.getMetadata().get("reasoningContent"))
                .contains("REASON-1", "REASON-2", "REASON-3", "REASON-4", "REASON-5", "REASON-6", "REASON-7",
                        "REASON-8");
        verify(this.factStore).publishSummary(eq(SESSION), any(), anyLong(), anyLong(), any());
    }

    @Test
    void secondaryOverflowShrinksOnlyLatestClosedToolResultAndKeepsTextReasoningAndPending() {
        String hugeResult = "R".repeat(500_000);
        this.turns.add(turn(1L, "OLD-TEXT-" + "x".repeat(50_000), "OLD-REASON"));
        this.turns.add(toolTurn(2L, "call-2", "model-2", "LATEST-BODY", "LATEST-REASON", hugeResult));
        this.turns.add(turn(3L, "PENDING-BODY", "PENDING-REASON"));
        when(this.factStore.listPending(SESSION)).thenReturn(List.of(
                new PendingCard("card-1", "CONFIRM", PendingStatus.PENDING, "turn-3")));

        ModelCallPreparer.PreparedModelCall prepared = this.preparer.prepareModelCall(
                request(new BudgetPolicy.UsageAnchor(1_000L), true, null));

        assertThat(prepared.compacted()).isTrue();
        assertThat(prepared.reason()).isEqualTo("OVERFLOW_MINIMIZED");
        assertThat(prepared.compactionLevel()).isEqualTo("OVERFLOW");
        assertThat(prepared.messages()).extracting(Message::getText)
                .anyMatch(text -> text.contains("LATEST-BODY"))
                .anyMatch(text -> text.contains("PENDING-BODY"))
                .noneMatch(text -> text.contains("OLD-TEXT-"))
                .noneMatch(text -> text.contains("R".repeat(100)));
        assertThat(prepared.projection().messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(com.example.configmgr.ai.projection.ProjectionMessage::content)
                .contains("[summary-covered]");
        assertThat(prepared.messages()).extracting(message -> message.getMetadata().get("reasoningContent"))
                .contains("OLD-REASON", "LATEST-REASON", "PENDING-REASON");
        verify(this.summaryClient, never()).summarize(any(), any());
    }
}
