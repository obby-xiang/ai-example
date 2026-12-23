package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.service.ReviewService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerReviewAssignmentTest {

    private static final String RUN_ID = "run-first-round-review";

    private static final String SESSION_ID = "session-first-round-review";

    private static final long TASK_ID = 61L;

    private static final String HOST_FORM_ID = ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID);

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(new AiProperties());

    private final ReviewService reviewService = mock(ReviewService.class);

    private final AiProperties properties = new AiProperties();

    private RequestContextUtils.SafeCloseable identity;

    private SpToolCallingManager manager;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        ReviewAssignmentForm form = new ReviewAssignmentForm(this.store, this.registry, this.gate,
                new MessageJsonCodec(), this.properties, this.reviewService);
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
                new MessageJsonCodec(), mock(ToolActivityBeacon.class), this.cancellations, this.limiter, List.of(),
                null, null, null, null, this.properties, null) {
            @Override
            String delegateSingle(Prompt prompt, PendingToolCall pending) {
                return "已收到提交复核请求";
            }
        };
        this.manager.setReviewAssignmentForm(form);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of()).toMap());
        this.store.save(snapshot);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(AiToolNames.START_REVIEW)).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(AiToolNames.START_REVIEW)).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(AiToolNames.START_REVIEW)).thenReturn(ToolMeta.Category.U);
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(new Job());
        Reviewer reviewer = new Reviewer();
        reviewer.setId("102");
        reviewer.setName("复核人02");
        when(this.reviewService.listReviewers()).thenReturn(List.of(reviewer));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void firstRoundSettledStartReviewParksReviewerFormAtBatchHandoff() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(HOST_FORM_ID));

        PendingToolCall hostForm = this.store.pending(RUN_ID, HOST_FORM_ID);
        assertThat(hostForm).isNotNull();
        assertThat(hostForm.isHostIssued()).isTrue();
        assertThat(hostForm.getName()).isEqualTo("generative_form");
        assertThat(hostForm.getArguments()).contains("\"purpose\":\"ASSIGN_REVIEWER\"")
                .contains("\"reviewerId\"").contains("\"102\"");
        assertThat(hostForm.getToolCallId()).isEqualTo(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(this.store.pending(RUN_ID, "call-review-1").effectiveOutcome())
                .isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.OK);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
    }

    @Test
    void invalidPrecheckDoesNotParkFormAndReturnsToolResultNormally() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(null);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> HOST_FORM_ID.equals(pending.getToolCallId()));
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()));
    }

    @Test
    void precheckInfrastructureFailurePropagatesBeforeBatchSettlement() {
        when(this.reviewService.assignablePrecheckForReview(TASK_ID))
                .thenThrow(new IllegalStateException("precheck storage unavailable"));

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("precheck storage unavailable");

        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.get(RUN_ID).getToolSteps()).isZero();
    }

    @Test
    void reviewerCandidateReadFailurePropagatesBeforeBatchSettlement() {
        when(this.reviewService.listReviewers())
                .thenThrow(new IllegalStateException("reviewer config unavailable"));

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("reviewer config unavailable");

        assertThat(this.store.pending(RUN_ID, HOST_FORM_ID)).isNull();
        assertThat(this.store.get(RUN_ID).getToolSteps()).isZero();
    }

    @Test
    void sameDeterministicHostToolCallIdPreventsDuplicateFormAcrossRepeatBatches() {
        PendingToolCall existing = new PendingToolCall();
        existing.setToolCallId(HOST_FORM_ID);
        existing.setName("generative_form");
        existing.setKind(PendingToolCall.KIND_FRONTEND);
        existing.setArguments("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"fields\":[]}}");
        existing.setHostIssued(true);
        existing.setStatus(PendingToolCall.PENDING);
        this.store.putPending(RUN_ID, existing);

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

        assertThat(result.returnDirect()).isFalse();
        long hostForms = this.store.pendingsLenient(RUN_ID).stream()
                .filter(pending -> pending != null && pending.isHostIssued()
                        && "generative_form".equals(pending.getName()))
                .count();
        assertThat(hostForms).isEqualTo(1);
        assertThat(HOST_FORM_ID).isEqualTo(ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
    }

    private static Prompt prompt() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage("提交复核")), options);
    }

    private static ChatResponse response() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-review-1", "function",
                        AiToolNames.START_REVIEW, "{}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }
}
