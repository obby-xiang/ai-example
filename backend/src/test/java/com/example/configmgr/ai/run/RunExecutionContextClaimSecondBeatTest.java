package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3d 轨道 D：入口组合写门通过后，执行期第二拍仍必须复核 claim。
 *
 * <p>本类不复用 {@code RecoveryCoordinatorExecuteTest}；全部 Lua 断言落在现有
 * {@link FakeLeaseRedis} 的同槽语义上（claim/run/fence/ledger 同一 {@code {c:<cid>}} tag）。
 */
class RunExecutionContextClaimSecondBeatTest {

    private static final String CONVERSATION = "conv-d-claim-second-beat";

    private static final String RUN_ID = TestRunIds.of(CONVERSATION, "run-d");

    private static final String TURN_ID = "turn-d-real";

    private static final String TOOL_CALL_ID = "call-d";

    private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final LeaseService leases = new LeaseService(this.fake.redis, this.properties,
            new FakeRenewScheduler(), "inst-d");

    private final RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private RequestContextUtils.SafeCloseable identity;

    private LeaseService.Lease runLease;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store.create(RUN_ID, CONVERSATION, AiContext.empty(), List.of(), this.codec, null, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), null, "继续", System.currentTimeMillis());
        this.runLease = this.leases.acquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
                Duration.ofSeconds(60)).lease();
    }

    @AfterEach
    void tearDown() {
        this.leases.stopDriving(this.runLease);
        this.identity.close();
    }

    @Test
    void entryPrecheckThenClaimTakeoverRejectsSnapshotFactToolClaimLedgerAndSettlement() {
        ClaimToken oldToken = claim("owner-old");
        assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "entry precheck"))
                .as("入口预检期间 claim 仍属于当前执行者").isTrue();

        LeaseService.Lease oldLease = this.leases
                .heldLease(ClaimCoordinator.claimKey(CONVERSATION), "owner-old").orElseThrow();
        this.leases.stopDriving(oldLease);
        this.leases.release(oldLease);
        ClaimToken newToken = claim("owner-new");
        assertThat(newToken.fence()).isGreaterThan(oldToken.fence());

        // 第二拍：入口预检之后 claim 已被接管，所有写面必须重新拒绝旧 token。
        assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "execution second beat")).isFalse();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        snapshot.setStatus(RunSnapshot.DONE);
        assertThat(this.store.save(snapshot, oldToken)).as("旧 claim 不得写快照").isFalse();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

        ConversationFactStore facts = new ConversationFactStore(this.fake.redis, this.properties,
                Clock.fixed(Instant.ofEpochMilli(this.fake.nowMs()), ZoneOffset.UTC));
        TurnFact turn = new TurnFact(TURN_ID, 0L, 1L, null, Instant.ofEpochMilli(this.fake.nowMs()),
                "DONE", List.of());
        assertThatThrownBy(() -> facts.append(CONVERSATION, turn, oldToken))
                .as("旧 claim 不得追加 B1 事实")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");
        assertThatThrownBy(() -> facts.replaceTurn(CONVERSATION, turn, oldToken))
                .as("旧 claim 不得替换 B1 turn")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        PendingToolCall pending = pending();
        RunStore.ClaimResult claimResult = this.store.tryClaimExecution(RUN_ID, TOOL_CALL_ID, "exec", oldToken);
        assertThat(claimResult.isWon()).as("旧 claim 不得认领工具执行").isFalse();
        this.store.appendLedger(RUN_ID, pending, "result", oldToken);
        assertThat(this.fake.lists).as("旧 claim 不得追加台账")
                .doesNotContainKey(this.store.ledgerKey(RUN_ID));
        assertThatThrownBy(() -> this.store.isExecutionCompletedWithLedger(
                RUN_ID, pending, "result", 1L, "exec", false, oldToken))
                .as("旧 claim 不得结算工具结果")
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.store.isWritePermitted(RUN_ID, newToken, "new owner second beat")).isTrue();
        assertThat(tagOf(this.store.ledgerKey(RUN_ID))).isEqualTo(RunKeyScope.tag(RUN_ID));
        assertThat(ClaimCoordinator.claimKey(CONVERSATION))
                .isEqualTo(ConversationFactStore.baseKey(CONVERSATION) + ":claim");
    }

    @Test
    void executionChainPassesClaimToSnapshotFactToolClaimLedgerAndSettlement() throws IOException {
        String rcs = Files.readString(Path.of(
                "src/main/java/com/example/configmgr/ai/run/ResilientChatService.java"), StandardCharsets.UTF_8);
        String tools = Files.readString(Path.of(
                "src/main/java/com/example/configmgr/ai/gate/SpToolCallingManager.java"), StandardCharsets.UTF_8);

        assertThat(rcs).as("首轮入口不得再降级为 runId-only chat")
                .doesNotContain("chat(context.runId(), request, out)");
        assertThat(rcs).as("RCS 首轮必须消费 RunExecutionContext.turnId")
                .contains("context.turnId()");
        assertThat(rcs).as("快照/事实写口必须携带 claim")
                .contains("claimToken()")
                .doesNotContain("this.store.save(snapshot);")
                .doesNotContain("replaceTurn(sessionId, adapted.turn())");
        assertThat(tools).as("工具认领/台账/结算必须携带 claim")
                .contains("tryClaimExecution(")
                .contains("isExecutionCompletedWithLedger(")
                .contains("claimToken()");
    }

    private ClaimToken claim(String owner) {
        LeaseService.Lease lease = this.leases.acquireFenced(ClaimCoordinator.claimKey(CONVERSATION),
                ClaimCoordinator.claimFenceKey(CONVERSATION), CLAIM_TTL, owner).lease();
        return new ClaimToken(owner, lease.epoch(), Instant.now().plus(CLAIM_TTL));
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName("start_publish");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        return pending;
    }

    private static String tagOf(String key) {
        int start = key.indexOf('{');
        int end = key.indexOf('}');
        return start < 0 || end <= start ? null : key.substring(start, end + 1);
    }
}
