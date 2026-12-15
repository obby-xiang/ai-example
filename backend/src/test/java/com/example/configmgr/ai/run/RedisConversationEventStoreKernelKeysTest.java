package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisConversationEventStoreKernelKeysTest {

    private static final String CID = "conv-kernel-keys";

    private static final String RUN_ACTIVE = CID + ".11111111-1111-1111-1111-111111111111";

    private static final String RUN_ATTEMPT = CID + ".22222222-2222-2222-2222-222222222222";

    private static final String RUN_INDEXED = CID + ".33333333-3333-3333-3333-333333333333";

    @Test
    void skipsNullsButKeepsIndexedAndMetaKnownRunIds() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        Map<String, String> meta = fake.hashTables.computeIfAbsent(
                ConversationFactStore.metaKey(CID), ignored -> new LinkedHashMap<>());
        meta.put("activeRunId", RUN_ACTIVE);
        meta.put("terminalAttempt", RUN_ATTEMPT);
        fake.zsetsByKey.computeIfAbsent(ConversationFactStore.runsKey(CID),
                ignored -> new LinkedHashMap<>()).put(RUN_INDEXED, 1.0);
        fake.strings.put(ConversationFactStore.runCountKey(CID), "1");

        assertThat(RedisConversationEventStore.perRunKernelKeys(fake.redis, CID))
                .containsExactlyInAnyOrderElementsOf(expectedKeys());
    }

    @Test
    void missingOrInvalidRunCountFailsClosedInsteadOfReturningPartialKeys() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        fake.hashTables.computeIfAbsent(ConversationFactStore.metaKey(CID),
                ignored -> new LinkedHashMap<>()).put("activeRunId", RUN_ACTIVE);

        assertThatThrownBy(() -> RedisConversationEventStore.perRunKernelKeys(fake.redis, CID))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    private static List<String> expectedKeys() {
        return List.of(
                RedisConversationEventStore.ackKey(CID, RUN_ACTIVE),
                RedisConversationEventStore.terminalAttemptKey(CID, RUN_ACTIVE),
                RedisConversationEventStore.terminalReceiptKey(CID, RUN_ACTIVE),
                RedisConversationEventStore.ackKey(CID, RUN_ATTEMPT),
                RedisConversationEventStore.terminalAttemptKey(CID, RUN_ATTEMPT),
                RedisConversationEventStore.terminalReceiptKey(CID, RUN_ATTEMPT),
                RedisConversationEventStore.ackKey(CID, RUN_INDEXED),
                RedisConversationEventStore.terminalAttemptKey(CID, RUN_INDEXED),
                RedisConversationEventStore.terminalReceiptKey(CID, RUN_INDEXED));
    }
}
