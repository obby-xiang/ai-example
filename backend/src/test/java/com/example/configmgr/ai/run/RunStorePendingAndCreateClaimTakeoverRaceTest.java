package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3d 轨道 A：{@code RunStore} 的条件创建与挂起条目写入必须在 Lua 内复核会话 claim。
 *
 * <p>接管被 {@link FakeLeaseRedis#beforeScript} 精确插在"Java 预检通过、脚本尚未执行"之间：
 * 两个写口的 Java 预检此时都已放行，只有同槽 Lua 的 claim 期望值能挡住这一拍。
 * 条件创建覆盖无租约与持租两条脚本（{@code RUN_CREATE_IF_ABSENT} /
 * {@code RUN_FENCED_CREATE_IF_ABSENT}）。
 */
class RunStorePendingAndCreateClaimTakeoverRaceTest {

    private static final String CONVERSATION = "conv-a-run-race";

    private static final String RUN_ID = TestRunIds.of(CONVERSATION, "run-a-race");

    private static final String TURN_ID = "turn-a-race";

    private static final String TOOL_CALL_ID = "call-a-race";

    private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final LeaseService leases = new LeaseService(this.fake.redis, this.properties,
            new FakeRenewScheduler(), "inst-a-race");

    private final RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store.create(RUN_ID, CONVERSATION, AiContext.empty(), List.of(), this.codec, null, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), null, "继续", System.currentTimeMillis());
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsConditionalCreateWithoutCreatingSnapshot() {
        ClaimToken token = claim("owner-create");
        this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION, RUN_ID, TURN_ID, token));
        RunSnapshot snapshot = this.store.get(RUN_ID);
        this.fake.dropKey(this.store.runKey(RUN_ID));
        this.fake.dropKey(this.store.runStateKey(RUN_ID));

        this.fake.beforeScript(() -> setClaim("9|owner-create-over"));

        assertThat(this.store.isCreatedIfAbsent(snapshot))
                .as("预检通过后 claim 被接管：Lua 必须拒绝条件创建")
                .isFalse();
        assertThat(this.fake.string(this.store.runKey(RUN_ID))).as("不得留下快照").isNull();
        assertThat(this.fake.string(this.store.runStateKey(RUN_ID))).as("不得留下状态键").isNull();
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsFencedConditionalCreateWithoutCreatingSnapshot() {
        LeaseService.Lease runLease = this.leases.acquireFenced(this.store.runLeaseKey(RUN_ID),
                this.store.fenceKey(RUN_ID), Duration.ofSeconds(60)).lease();
        try {
            ClaimToken token = claim("owner-fenced-create");
            this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION, RUN_ID, TURN_ID, token));
            RunSnapshot snapshot = this.store.get(RUN_ID);
            this.fake.dropKey(this.store.runKey(RUN_ID));
            this.fake.dropKey(this.store.runStateKey(RUN_ID));

            this.fake.beforeScript(() -> setClaim("9|owner-fenced-over"));

            assertThat(this.store.isCreatedIfAbsent(snapshot))
                    .as("持租分支：claim 在 Lua 前被接管同样必须拒建")
                    .isFalse();
            assertThat(this.fake.string(this.store.runKey(RUN_ID))).as("不得留下快照").isNull();
        } finally {
            this.leases.stopDriving(runLease);
        }
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsPendingWriteWithoutTouchingHashOrTtl() {
        ClaimToken token = claim("owner-pending");
        this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION, RUN_ID, TURN_ID, token));
        this.store.putPending(RUN_ID, pending(TOOL_CALL_ID));
        String pendingKey = this.store.pendingKey(RUN_ID);
        String storedAfterFirstBeat = this.fake.table(pendingKey).get(TOOL_CALL_ID);
        Duration ttlAfterFirstBeat = this.fake.expiry(pendingKey);
        int hashPutsBefore = this.fake.templateHashPuts.get();

        this.fake.beforeScript(() -> setClaim("9|owner-pending-over"));

        assertThatThrownBy(() -> this.store.putPending(RUN_ID, pending("call-a-race-2")))
                .as("预检通过后 claim 被接管：Lua 必须拒绝挂起条目写入")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("Conversation claim lost");

        assertThat(this.fake.table(pendingKey)).as("拒写不得写入新条目")
                .doesNotContainKey("call-a-race-2");
        assertThat(this.fake.table(pendingKey).get(TOOL_CALL_ID))
                .as("拒写不得改动既有条目").isEqualTo(storedAfterFirstBeat);
        assertThat(this.fake.expiry(pendingKey)).as("拒写不得改动挂起键 TTL").isEqualTo(ttlAfterFirstBeat);
        assertThat(this.fake.templateHashPuts.get())
                .as("挂起条目只能走同槽 Lua（claim 校验与 HSET/TTL 同一原子步），不得在脚本外单独 HSET")
                .isEqualTo(hashPutsBefore);
    }

    private ClaimToken claim(String owner) {
        LeaseService.Lease lease = this.leases.acquireFenced(ClaimCoordinator.claimKey(CONVERSATION),
                ClaimCoordinator.claimFenceKey(CONVERSATION), CLAIM_TTL, owner).lease();
        return new ClaimToken(owner, lease.epoch(), Instant.now().plus(CLAIM_TTL));
    }

    private void setClaim(String value) {
        this.fake.redis.opsForValue().set(ClaimCoordinator.claimKey(CONVERSATION), value, CLAIM_TTL);
    }

    private static PendingToolCall pending(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("start_publish");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }
}
