package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResilientChatServiceArtifactProjectionTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static final ArtifactRef REF = new ArtifactRef("file-1", 3L, SHA, "报告.xlsx",
            "application/vnd.ms-excel", 4096L, "导出完成", "预览");

    private static TurnFact artifactTurn() {
        Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1");
        return new TurnFact("turn-1", 1L, 2L, null, Instant.parse("2026-12-13T00:00:00Z"), "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                                List.of(new PartFact("call-1", 1, "tool_call", "read_file\u0000{}")), metadata),
                        new MessageFact("m2", 2L, "tool", "FINAL",
                                List.of(new PartFact("call-1", 1, "artifact_ref",
                                        "{\"artifactId\":\"file-1\",\"version\":3}")), metadata)));
    }

    private static TurnFact plainTurn() {
        Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call-1");
        return new TurnFact("turn-1", 1L, 2L, null, Instant.parse("2026-12-13T00:00:00Z"), "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                                List.of(new PartFact("call-1", 1, "tool_call", "read_file\u0000{}")), metadata),
                        new MessageFact("m2", 2L, "tool", "FINAL",
                                List.of(new PartFact("call-1", 1, "tool_result", "full-result")), metadata)));
    }

    private static ResilientChatService service(ConversationFactStore factStore) {
        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.buildContextMessage(any())).thenReturn("task-view");
        com.example.configmgr.ai.tool.ToolRegistry toolRegistry =
                mock(com.example.configmgr.ai.tool.ToolRegistry.class);
        when(toolRegistry.forContext(any())).thenReturn(List.of());
        ResilientChatService service = new ResilientChatService(null, null, null, null,
                toolRegistry, contextBuilder, null, new AiProperties(), null, null, null);
        ReflectionTestUtils.setField(service, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());
        return service;
    }

    private static ConversationSnapshot snapshot(TurnFact turn) {
        return new ConversationSnapshot("conv-1", 1L, 101L, Instant.now(), Instant.now(),
                Instant.now(), "ACTIVE", 1, 2L, List.of(turn), null, List.of(), false);
    }

    @Test
    void buildProjectionBatchReadsWindowArtifactRefsOnce() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(eq("conv-1"), anyInt(), anySet())).thenReturn(snapshot(artifactTurn()));
        when(factStore.listPending("conv-1")).thenReturn(List.of());
        when(factStore.findArtifactRefs(eq("conv-1"), any())).thenReturn(Map.of("file-1:3", REF));

        ModelProjection projection = service(factStore).buildProjection("conv-1", new AiContext(), true, "now");

        String toolContent = projection.messages().stream()
                .filter(message -> "tool".equals(message.role()))
                .findFirst().orElseThrow().content();
        assertThat(toolContent).contains("\"artifactId\":\"file-1\"", "\"verifiable\":true");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> fields = ArgumentCaptor.forClass(Collection.class);
        verify(factStore, times(1)).findArtifactRefs(eq("conv-1"), fields.capture());
        assertThat(fields.getValue()).containsExactly("file-1:3");
    }

    @Test
    void buildProjectionFailsClosedWhenArtifactRefMissing() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(eq("conv-1"), anyInt(), anySet())).thenReturn(snapshot(artifactTurn()));
        when(factStore.listPending("conv-1")).thenReturn(List.of());
        when(factStore.findArtifactRefs(eq("conv-1"), any())).thenReturn(Map.of());

        assertThatThrownBy(() -> service(factStore).buildProjection("conv-1", new AiContext(), true, "now"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void buildProjectionFailsClosedWhenArtifactRefReadFails() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(eq("conv-1"), anyInt(), anySet())).thenReturn(snapshot(artifactTurn()));
        when(factStore.listPending("conv-1")).thenReturn(List.of());
        when(factStore.findArtifactRefs(eq("conv-1"), any()))
                .thenThrow(new IllegalStateException("fact store down"));

        assertThatThrownBy(() -> service(factStore).buildProjection("conv-1", new AiContext(), true, "now"))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void buildProjectionSkipsArtifactReadWhenNoRef() {
        ConversationFactStore factStore = mock(ConversationFactStore.class);
        when(factStore.loadTail(eq("conv-1"), anyInt(), anySet())).thenReturn(snapshot(plainTurn()));
        when(factStore.listPending("conv-1")).thenReturn(List.of());

        ModelProjection projection = service(factStore).buildProjection("conv-1", new AiContext(), true, "now");

        assertThat(projection.messages()).filteredOn(message -> "tool".equals(message.role()))
                .extracting(ProjectionMessage::content)
                .contains("full-result");
        verify(factStore, never()).findArtifactRefs(any(), any());
    }

}
