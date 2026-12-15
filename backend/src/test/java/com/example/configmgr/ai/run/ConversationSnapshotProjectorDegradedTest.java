package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConversationSnapshotProjectorDegradedTest {

    private static final String CID = "1001";

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private ConversationSnapshot factSnapshot(boolean degraded) {
        return new ConversationSnapshot(CID, 1L, 101L, NOW, NOW, NOW.plusSeconds(86400),
                "ACTIVE", 1, 1L, List.of(), null, List.of(), degraded);
    }

    private ConversationSnapshotProjector projector(ConversationFactStore facts, ConversationEventStore events) {
        return new ConversationSnapshotProjector(facts, events);
    }

    @Test
    void projectPropagatesDegradedFactSnapshotToViewSnapshot() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(facts.load(CID)).thenReturn(factSnapshot(true));
        when(facts.listPendingFacts(CID)).thenReturn(List.of());
        when(events.head(CID)).thenReturn(
                new ConversationEventStore.ConversationHead(0L, 0L, null, "IDLE", 1L, 0L));

        ConversationViewSnapshot projected = projector(facts, events).project(CID);

        assertThat(projected.degraded()).isTrue();
        assertThat(projected.conversationId()).isEqualTo(CID);
    }

    @Test
    void projectKeepsCompleteFactSnapshotNotDegraded() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ConversationEventStore events = mock(ConversationEventStore.class);
        when(facts.load(CID)).thenReturn(factSnapshot(false));
        when(facts.listPendingFacts(CID)).thenReturn(List.of());
        when(events.head(CID)).thenReturn(
                new ConversationEventStore.ConversationHead(0L, 0L, null, "IDLE", 1L, 0L));

        ConversationViewSnapshot projected = projector(facts, events).project(CID);

        assertThat(projected.degraded()).isFalse();
    }

    @Test
    void snapshotTemplatePreservesDegradedFlag() {
        ConversationViewSnapshot base = new ConversationViewSnapshot(CID, 1L, 0L, "run-1", "RUNNING",
                List.of(), List.of(), true);

        String template = RedisConversationEventStore.snapshotTemplate(base);

        assertThat(template).contains("\"degraded\":true");
    }

    @Test
    void applyCandidateAndWithPositionPreserveDegradedFlag() {
        ConversationSnapshotProjector projector = projector(mock(ConversationFactStore.class),
                mock(ConversationEventStore.class));
        ConversationViewSnapshot base = new ConversationViewSnapshot(CID, 1L, 0L, "run-1", "RUNNING",
                List.of(), List.of(), true);
        ConversationDelta delta = new ConversationDelta(CID, 1L, 1L, "run-1", "part_delta",
                Map.of("role", "ASSISTANT", "partKind", "text", "content", "hello"),
                "m1", "p1", true, false, null);

        ConversationViewSnapshot applied = projector.applyCandidate(base, delta);

        assertThat(applied.degraded()).isTrue();
        assertThat(applied.messages()).hasSize(1);
        assertThat(applied.withPosition(2L, 3L).degraded()).isTrue();
        assertThat(Set.of(applied.messages().getFirst().messageId())).containsExactly("m1");
    }
}
