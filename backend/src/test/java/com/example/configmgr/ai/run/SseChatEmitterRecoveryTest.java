package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class SseChatEmitterRecoveryTest {

    private static final String SESSION_ID = "s-sse-recovery";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "resume");

    private static final String CONVERSATION_ID = RunIds.conversationIdOf(RUN_ID);

    private static final String MESSAGE_ID = RUN_ID + ":m2";

    private final RunStore store = mock(RunStore.class);

    private final ConversationEventStore events = mock(ConversationEventStore.class);

    private final ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);

    @BeforeEach
    void setUp() {
        when(this.store.claimFor(RUN_ID)).thenReturn(new ClaimToken("owner", 3L, Instant.now()));
        when(this.store.heldRunEpoch(RUN_ID)).thenReturn(7L);
        when(this.projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void missingExecutionClaimRejectsArchiveAndThrowsAuthorityError() {
        when(this.store.claimFor(RUN_ID)).thenReturn(null);
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        assertThatThrownBy(() -> emitter.start(SESSION_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conversation run authority is not active");
        verify(this.events, never()).append(any(ConversationEventCandidate.class));
        assertThat(wire.types()).isEmpty();
    }

    @Test
    void missingRunLeaseRejectsArchiveAndThrowsAuthorityError() {
        when(this.store.heldRunEpoch(RUN_ID)).thenReturn(0L);
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        assertThatThrownBy(() -> emitter.start(SESSION_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conversation run authority is not active");
        verify(this.events, never()).append(any(ConversationEventCandidate.class));
        assertThat(wire.types()).isEmpty();
    }

    @Test
    void archiveRejectingStaleClaimFenceSuppressesLiveFrame() {
        ClaimToken staleToken = new ClaimToken("owner", 3L, Instant.now());
        when(this.store.claimFor(RUN_ID)).thenReturn(staleToken);
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        List<ConversationEventCandidate> attempted = new ArrayList<>();
        when(this.events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            attempted.add(candidate);
            throw new AiStateUnavailableException("run authority invalid");
        });
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);

        assertThat(attempted).singleElement()
                .satisfies(candidate -> assertThat(candidate.claimFence()).isEqualTo(3L));
        assertThat(wire.types()).isEmpty();
    }

    @Test
    void archiveFailureEmitsUnknownErrorInsteadOfLocalBusinessSequence() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        when(this.events.append(any(ConversationEventCandidate.class)))
                .thenAnswer(invocation -> appendResult(invocation.getArgument(0), 41L))
                .thenThrow(new AiStateUnavailableException("archive unavailable"));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);
        emitter.isTextStarted();
        SseChatEmitter.TerminalEmitOutcome terminal = emitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);

        assertThat(terminal).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(wire.types()).containsExactly("start", "error");
        assertThat(wire.frames().getFirst()).containsEntry("seq", 41L);
        assertThat(wire.frames().getLast())
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .doesNotContainKey("seq");
    }

    @Test
    void recoveryFailureDoesNotInventSequenceForUnknownTerminal() {
        when(this.projector.project(CONVERSATION_ID))
                .thenThrow(new AiStateUnavailableException("coveredSeq unavailable"));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);
        emitter.done(Map.of(), "test-model", Map.of());

        assertThat(wire.types()).containsExactly("error");
        assertThat(wire.frames().getFirst())
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .doesNotContainKey("seq");
    }

    @Test
    void recoveryRedisConnectionFailureDoesNotInventSequenceForUnknownTerminal() {
        when(this.projector.project(CONVERSATION_ID))
                .thenThrow(new RedisConnectionFailureException("connection lost"));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);
        emitter.done(Map.of(), "test-model", Map.of());

        assertThat(wire.types()).containsExactly("error");
        assertThat(wire.frames().getFirst())
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .doesNotContainKey("seq");
    }

    @Test
    void appendQueryTimeoutMarksTerminalSequenceUnknown() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        when(this.events.append(any(ConversationEventCandidate.class)))
                .thenAnswer(invocation -> appendResult(invocation.getArgument(0), 41L))
                .thenThrow(new QueryTimeoutException("command timed out"));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);
        emitter.isTextStarted();
        SseChatEmitter.TerminalEmitOutcome terminal = emitter.doneWithOutcome(
                Map.of(), "test-model", Map.of(), null);

        assertThat(terminal).isEqualTo(SseChatEmitter.TerminalEmitOutcome.CONFLICT);
        assertThat(wire.types()).containsExactly("start", "error");
        assertThat(wire.frames().getFirst()).containsEntry("seq", 41L);
        assertThat(wire.frames().getLast())
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true)
                .doesNotContainKey("seq");
    }

    @Test
    void duplicateDoneWithOutcomeReturnsTerminalIdempotent() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        SseChatEmitter.TerminalEmitOutcome first = emitter.doneWithOutcome(
                Map.of("totalTokens", 2), "test-model", Map.of("cancelled", false), null);
        SseChatEmitter.TerminalEmitOutcome duplicate = emitter.doneWithOutcome(
                Map.of("totalTokens", 2), "test-model", Map.of("cancelled", false), null);

        assertThat(first).isEqualTo(SseChatEmitter.TerminalEmitOutcome.APPENDED);
        assertThat(duplicate).isEqualTo(SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT);
        assertThat(wire.types()).containsExactly("done");
    }

    @Test
    void originalErrorAfterArchiveFailureKeepsItsCodeMessageAndExtra() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        when(this.events.append(any(ConversationEventCandidate.class)))
                .thenThrow(new AiStateUnavailableException("append outcome unknown"));
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.start(SESSION_ID);
        emitter.error(ErrorCodes.AI_RUN_FAILED, "original failure", Map.of("reason", "model"));

        assertThat(wire.types()).containsExactly("error");
        assertThat(wire.frames().getFirst())
                .containsEntry("code", ErrorCodes.AI_RUN_FAILED)
                .containsEntry("message", "original failure")
                .containsEntry("reason", "model")
                .containsEntry("unconfirmed", true)
                .doesNotContainKey("seq");
    }

    @Test
    void appendConflictKeepsOriginalException() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        FactAccessException conflict = FactAccessException.conflict("eventId idempotency conflict");
        when(this.events.append(any(ConversationEventCandidate.class))).thenThrow(conflict);
        SseChatEmitter emitter = emitter();

        assertThatThrownBy(() -> emitter.start(SESSION_ID)).isSameAs(conflict);
    }

    @Test
    void appendIllegalStateKeepsOriginalException() {
        stubRecoveredArchive(40L, List.of(), emptySnapshot(40L));
        IllegalStateException damaged = new IllegalStateException("invalid snapshot template");
        when(this.events.append(any(ConversationEventCandidate.class))).thenThrow(damaged);
        SseChatEmitter emitter = emitter();

        assertThatThrownBy(() -> emitter.start(SESSION_ID)).isSameAs(damaged);
    }

    @Test
    void resumedEmitterContinuesCoveredSeqAndPerRunEventId() {
        stubRecoveredArchive(40L, archivedRunEvents(), openTextSnapshot(40L, "hello"));
        List<ConversationEventCandidate> appended = new ArrayList<>();
        when(this.events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            appended.add(candidate);
            return appendResult(candidate, 41L);
        });
        SseChatEmitter emitter = emitter();
        FrameWire wire = FrameWire.attachTo(emitter);

        emitter.delta("!");

        assertThat(appended).singleElement().satisfies(candidate ->
                assertThat(candidate.eventId()).isEqualTo(RUN_ID + ":delta:4"));
        assertThat(wire.types()).containsExactly("delta");
        assertThat(wire.frames().getFirst()).containsEntry("seq", 41L);
    }

    @Test
    void resumedEmitterRestoresOpenTextBoundaryAndTranscript() {
        stubRecoveredArchive(40L, archivedRunEvents(), openTextSnapshot(40L, "hello"));
        when(this.events.append(any(ConversationEventCandidate.class)))
                .thenAnswer(invocation -> appendResult(invocation.getArgument(0), 41L));
        SseChatEmitter emitter = emitter();
        FrameWire.attachTo(emitter);

        boolean startedAgain = emitter.isTextStarted();
        emitter.delta("!");

        assertThat(startedAgain).isFalse();
        assertThat(emitter.transcriptFullText()).isEqualTo("hello!");
    }

    private SseChatEmitter emitter() {
        return new SseChatEmitter(RUN_ID, this.store, this.events, this.projector, null);
    }

    private void stubRecoveredArchive(long coveredSeq, List<ConversationDelta> runEvents,
                                      ConversationViewSnapshot snapshot) {
        when(this.projector.project(CONVERSATION_ID)).thenReturn(snapshot);
        when(this.events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(runEvents);
    }

    private static ConversationViewSnapshot emptySnapshot(long coveredSeq) {
        return new ConversationViewSnapshot(CONVERSATION_ID, 9L, coveredSeq, RUN_ID,
                RunSnapshot.RUNNING, List.of(), List.of(), false);
    }

    private static ConversationViewSnapshot openTextSnapshot(long coveredSeq, String text) {
        ConversationViewSnapshot.ViewPart textPart = new ConversationViewSnapshot.ViewPart(
                MESSAGE_ID + ":text", "text", text, true, false);
        ConversationViewSnapshot.ViewMessage message = new ConversationViewSnapshot.ViewMessage(
                MESSAGE_ID, "ASSISTANT", "STREAMING", List.of(textPart), Map.of());
        return new ConversationViewSnapshot(CONVERSATION_ID, 9L, coveredSeq, RUN_ID,
                RunSnapshot.RUNNING, List.of(message), List.of(), false);
    }

    private static List<ConversationDelta> archivedRunEvents() {
        return List.of(
                archivedEvent(38L, "start", null, null),
                archivedEvent(39L, "message_start", MESSAGE_ID, MESSAGE_ID + ":text"),
                archivedEvent(40L, "delta", MESSAGE_ID, MESSAGE_ID + ":text"));
    }

    private static ConversationDelta archivedEvent(long seq, String kind, String messageId, String partId) {
        return new ConversationDelta(CONVERSATION_ID, 9L, seq, RUN_ID, kind, Map.of(),
                messageId, partId, null, null, null);
    }

    private static AppendResult appendResult(ConversationEventCandidate candidate, long seq) {
        return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(), seq,
                candidate.version(), seq, 1L, false, "{}");
    }
}
