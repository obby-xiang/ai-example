package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationTerminalKernelSnapshotCoverageTest {

    private static final String CID = "conv-kernel-coverage";

    private static final String RUN = TestRunIds.of(CID, "coverage-run");

    private static final String TURN = "turn-coverage";

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ConversationEventStore events = mock(ConversationEventStore.class);

    private final ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);

    private final RecoveryViewMapper mapper = mock(RecoveryViewMapper.class);

    private final TerminalCommit terminalCommit = mock(TerminalCommit.class);

    private final ClaimToken claim = new ClaimToken("claim-owner", 11L, Instant.now().plusSeconds(60));

    private ConversationTerminalKernel kernel;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.kernel = new ConversationTerminalKernel(this.terminalCommit, this.facts, this.events,
                this.projector, this.mapper);
        when(this.terminalCommit.receipt(CID, RUN)).thenReturn(null);
        when(this.terminalCommit.beginFinalizing(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), anyString(), anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(3_600_000L);
        when(this.terminalCommit.commit(any(TerminalCommitCommand.class)))
                .thenReturn(new TerminalCommitResult(CID, RUN, "terminal:" + RUN + ":DONE", "DONE",
                        5L, 5L, 1L, 1L, 2L, 1L, 1L, false));
        when(this.events.head(CID)).thenReturn(new ConversationEventStore.ConversationHead(1L, 5L, RUN, "RUNNING",
                1L, 0L));
        when(this.facts.load(CID)).thenReturn(ConversationSnapshot.empty(CID));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of());
        when(this.facts.currentEpoch(CID)).thenReturn(1L);
        when(this.facts.currentFactVersion(CID)).thenReturn(0L);
        when(this.mapper.mapTurns(anyList(), any())).thenAnswer(invocation -> {
            List<TurnFact> turns = invocation.getArgument(0);
            List<Map<String, Object>> out = new ArrayList<>();
            for (TurnFact turn : turns) {
                for (MessageFact message : turn.messages()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("entryId", message.messageId());
                    item.put("type", StringUtilsUpper(message.role()));
                    item.put("text", message.parts().stream().map(PartFact::payload).findFirst().orElse(""));
                    out.add(item);
                }
            }
            return out;
        });
    }

    private static String StringUtilsUpper(String role) {
        return "user".equalsIgnoreCase(role) ? "USER" : "ASSISTANT";
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void extraActiveMessageInCurrentSnapshotIsPreservedWhenFinalTurnDoesNotCoverIt() {
        ConversationViewSnapshot current = snapshot(List.of(
                viewMessage("m-final", "ASSISTANT", List.of(viewPart("m-final:text", "text", "final"))),
                viewMessage("m-extra", "ASSISTANT", List.of(viewPart("p-extra", "text", "live extra")))));
        when(this.events.snapshot(CID)).thenReturn(current);
        when(this.projector.project(CID)).thenReturn(beforeSnapshot(List.of(
                viewMessage("m-proj", "ASSISTANT", List.of(viewPart("p-proj", "text", "projected"))))));

        ConversationTerminalKernel.Result result = this.kernel.tryCommit(run(), this.claim, RunSnapshot.DONE,
                finalTurn("final"), "lease-owner");

        assertThat(result.committed()).isTrue();
        ArgumentCaptor<TerminalCommitCommand> captor = ArgumentCaptor.forClass(TerminalCommitCommand.class);
        verify(this.terminalCommit).commit(captor.capture());
        List<ConversationViewSnapshot.ViewMessage> messages = captor.getValue().snapshotBase().messages();
        assertThat(messages).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-final", "m-extra", "m-proj");
        assertThat(partIds(messages, "m-extra")).containsExactly("p-extra");
        assertThat(partIds(messages, "m-proj")).containsExactly("p-proj");
        verify(this.projector).project(CID);
    }

    @Test
    void extraActivePartOnSameMessageIsPreservedWhenFinalTurnDoesNotCoverIt() {
        ConversationViewSnapshot current = snapshot(List.of(
                viewMessage("m-final", "ASSISTANT", List.of(
                        viewPart("m-final:text", "text", "final"),
                        viewPart("p-extra", "text", "live extra part")))));
        when(this.events.snapshot(CID)).thenReturn(current);
        when(this.projector.project(CID)).thenReturn(beforeSnapshot(List.of()));

        ConversationTerminalKernel.Result result = this.kernel.tryCommit(run(), this.claim, RunSnapshot.DONE,
                finalTurn("final"), "lease-owner");

        assertThat(result.committed()).isTrue();
        ArgumentCaptor<TerminalCommitCommand> captor = ArgumentCaptor.forClass(TerminalCommitCommand.class);
        verify(this.terminalCommit).commit(captor.capture());
        List<ConversationViewSnapshot.ViewMessage> messages = captor.getValue().snapshotBase().messages();
        assertThat(messages).filteredOn(message -> "m-final".equals(message.messageId())).singleElement()
                .satisfies(message -> assertThat(message.parts())
                        .extracting(ConversationViewSnapshot.ViewPart::partId)
                        .contains("m-final:text", "p-extra"));
        verify(this.projector).project(CID);
    }

    @Test
    void emptyCurrentSnapshotStillProjectsExtraMessagesFromProjector() {
        ConversationViewSnapshot current = snapshot(List.of());
        when(this.events.snapshot(CID)).thenReturn(current);
        when(this.projector.project(CID)).thenReturn(beforeSnapshot(List.of(
                viewMessage("m-proj", "ASSISTANT", List.of(viewPart("p-proj", "text", "projected"))))));

        ConversationTerminalKernel.Result result = this.kernel.tryCommit(run(), this.claim, RunSnapshot.DONE,
                finalTurn("final"), "lease-owner");

        assertThat(result.committed()).isTrue();
        verify(this.projector).project(CID);
        ArgumentCaptor<TerminalCommitCommand> captor = ArgumentCaptor.forClass(TerminalCommitCommand.class);
        verify(this.terminalCommit).commit(captor.capture());
        List<ConversationViewSnapshot.ViewMessage> messages = captor.getValue().snapshotBase().messages();
        assertThat(messages).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-final", "m-proj");
        assertThat(partIds(messages, "m-proj")).containsExactly("p-proj");
    }

    @Test
    void coveredActiveSnapshotSkipsProjectionAndKeepsSingleMessage() {
        ConversationViewSnapshot current = snapshot(List.of(
                viewMessage("m-final", "ASSISTANT", List.of(viewPart("m-final:text", "text", "final")))));
        when(this.events.snapshot(CID)).thenReturn(current);
        when(this.projector.project(CID)).thenReturn(beforeSnapshot(List.of(
                viewMessage("m-should-not-appear", "ASSISTANT", List.of(viewPart("p-proj", "text", "projected"))))));

        ConversationTerminalKernel.Result result = this.kernel.tryCommit(run(), this.claim, RunSnapshot.DONE,
                finalTurn("final"), "lease-owner");

        assertThat(result.committed()).isTrue();
        verify(this.projector, never()).project(CID);
        ArgumentCaptor<TerminalCommitCommand> captor = ArgumentCaptor.forClass(TerminalCommitCommand.class);
        verify(this.terminalCommit).commit(captor.capture());
        assertThat(captor.getValue().snapshotBase().messages())
                .extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .containsExactly("m-final");
        assertThat(captor.getValue().snapshotBase().messages().getFirst().parts())
                .extracting(ConversationViewSnapshot.ViewPart::partId)
                .containsExactly("m-final:text");
    }

    @Test
    void terminalCommitCommandCarriesClaimOwnerTokenAndRunLeaseOwner() {
        ConversationViewSnapshot current = snapshot(List.of(
                viewMessage("m-final", "ASSISTANT", List.of(viewPart("m-final:text", "text", "final")))));
        when(this.events.snapshot(CID)).thenReturn(current);

        ConversationTerminalKernel.Result result = this.kernel.tryCommit(run(), this.claim, RunSnapshot.DONE,
                finalTurn("final"), "lease-owner-r2");

        assertThat(result.committed()).isTrue();
        ArgumentCaptor<TerminalCommitCommand> captor = ArgumentCaptor.forClass(TerminalCommitCommand.class);
        verify(this.terminalCommit).commit(captor.capture());
        assertThat(captor.getValue().claimOwnerToken()).isEqualTo("claim-owner");
        assertThat(captor.getValue().runLeaseOwner()).isEqualTo("lease-owner-r2");
        verify(this.terminalCommit).beginFinalizing(eq(CID), eq(RUN), eq(1L), eq(11L), eq("claim-owner"),
                eq("lease-owner-r2"), eq("terminal:" + RUN + ":DONE"), eq("DONE"), eq(1L));
    }

    private RunSnapshot run() {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN);
        run.setSessionId(CID);
        run.setTurnId(TURN);
        run.setTenantId(1L);
        run.setUserId(101L);
        run.setStatus(RunSnapshot.RUNNING);
        run.setRunEpoch(1L);
        run.setCreatedAtMs(1_000L);
        return run;
    }

    private static TurnFact finalTurn(String text) {
        return new TurnFact(TURN, 1L, 1L, "req-final", Instant.now(), "FINAL", List.of(
                new MessageFact("m-final", 1L, "assistant", "FINAL",
                        List.of(new PartFact("m-final:text", 1, "text", text)))));
    }

    private static ConversationViewSnapshot snapshot(List<ConversationViewSnapshot.ViewMessage> messages) {
        return new ConversationViewSnapshot(CID, 1L, 5L, RUN, "RUNNING", messages, List.of(), false);
    }

    private static ConversationViewSnapshot beforeSnapshot(List<ConversationViewSnapshot.ViewMessage> messages) {
        return new ConversationViewSnapshot(CID, 1L, 5L, RUN, "RUNNING", messages, List.of(), false);
    }

    private static ConversationViewSnapshot.ViewMessage viewMessage(String messageId, String role,
                                                                     List<ConversationViewSnapshot.ViewPart> parts) {
        return new ConversationViewSnapshot.ViewMessage(messageId, role, "CLOSED", parts, Map.of());
    }

    private static ConversationViewSnapshot.ViewPart viewPart(String partId, String kind, String payload) {
        return new ConversationViewSnapshot.ViewPart(partId, kind, payload, false, true);
    }

    private static List<String> partIds(List<ConversationViewSnapshot.ViewMessage> messages, String messageId) {
        return messages.stream().filter(message -> messageId.equals(message.messageId()))
                .flatMap(message -> message.parts().stream())
                .map(ConversationViewSnapshot.ViewPart::partId)
                .toList();
    }
}
