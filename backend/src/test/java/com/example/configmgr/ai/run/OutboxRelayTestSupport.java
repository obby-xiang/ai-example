package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.TurnFact;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * relay 测试的 B1 绑定：只按 turn 存在性确认历史，不再依赖 transcript。
 */
public final class OutboxRelayTestSupport {

    private OutboxRelayTestSupport() {
    }

    public static void bindFactTurn(TerminalOutboxRelay relay, String sessionId, String runId) {
        ConversationFactStore store = mock(ConversationFactStore.class);
        Instant now = Instant.now();
        when(store.load(sessionId)).thenReturn(new ConversationSnapshot(sessionId, 1L, 101L, now, now, now,
                "ACTIVE", 1, 1L,
                List.of(new TurnFact(runId, 1L, 1L, null, now, "DONE", List.of())), null, List.of()));
        when(store.listPending(sessionId)).thenReturn(List.of());
        ReflectionTestUtils.setField(relay, "conversationFactStore", store);
    }

    public static void bindNoFact(TerminalOutboxRelay relay, String sessionId) {
        ConversationFactStore store = mock(ConversationFactStore.class);
        when(store.load(sessionId)).thenReturn(ConversationSnapshot.empty(sessionId));
        when(store.listPending(sessionId)).thenReturn(List.of());
        ReflectionTestUtils.setField(relay, "conversationFactStore", store);
    }
}
