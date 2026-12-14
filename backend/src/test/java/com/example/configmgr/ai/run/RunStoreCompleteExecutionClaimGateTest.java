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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * B3d 轨道 D 修复：{@code completeExecution} 的结算写口必须与执行上下文共用同一张会话 claim。
 *
 * <p>与 {@link RunExecutionContextClaimSecondBeatTest} 的分工：那一个覆盖快照/事实/工具认领/台账/
 * 结算-带台账；本类只覆盖<b>无台账结算</b>（超时/UNKNOWN 出口），并且断言落在真实存储结果上
 * （待决条目原文、工具认领证据、台账键），不是源码扫描。
 */
class RunStoreCompleteExecutionClaimGateTest {

    private static final String CONVERSATION = "conv-d-settlement";

    private static final String RUN_ID = TestRunIds.of(CONVERSATION, "run-settlement");

    private static final String TURN_ID = "turn-d-settlement";

    private static final String TOOL_CALL_ID = "call-settlement";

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
    void registeredClaimWritesSettlementAndTakeoverRejectsSecondBeatWithoutTouchingPendingOrLedger() {
        ClaimToken token = claim("owner-settle");
        this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION, RUN_ID, TURN_ID, token));

        this.store.putPending(RUN_ID, pending());
        RunStore.ClaimResult claimed = this.store.tryClaimExecution(RUN_ID, TOOL_CALL_ID, "inst-d", token);
        assertThat(claimed.isWon()).as("有效 claim + 已注册上下文：工具认领必须成功").isTrue();
        long claimedEpoch = claimed.epoch();

        assertThatCode(() -> this.store.completeExecution(RUN_ID, settled("ok"), claimedEpoch, "inst-d"))
                .as("有效 claim 下无台账结算必须可写")
                .doesNotThrowAnyException();
        PendingToolCall written = this.store.pendingLenient(RUN_ID, TOOL_CALL_ID);
        assertThat(written.getStatus()).as("结算写口必须把完成态落进待决条目").isEqualTo(PendingToolCall.EXECUTED);
        assertThat(written.getResultText()).isEqualTo("ok");
        String pendingAfterFirstBeat = rawPending();
        String toolClaimAfterFirstBeat = rawToolClaim();
        assertThat(pendingAfterFirstBeat).isNotNull();
        assertThat(toolClaimAfterFirstBeat).isEqualTo(claimedEpoch + "|inst-d");
        assertThat(this.fake.lists).as("completeExecution 不写台账").doesNotContainKey(this.store.ledgerKey(RUN_ID));

        takeoverClaim("owner-settle", "owner-taken");

        assertThatThrownBy(() -> this.store.completeExecution(RUN_ID, settled("second-beat"), claimedEpoch, "inst-d"))
                .as("claim 被接管后旧 token 的第二拍结算必须拒写")
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(rawPending()).as("拒写后待决条目必须逐字不变").isEqualTo(pendingAfterFirstBeat);
        assertThat(rawToolClaim()).as("拒写后工具认领证据不得被改写").isEqualTo(toolClaimAfterFirstBeat);
        assertThat(this.fake.lists).as("拒写后台账仍不得出现").doesNotContainKey(this.store.ledgerKey(RUN_ID));
        assertThat(this.store.isWritePermitted(RUN_ID, "execution settlement")).as("第二拍组合写门必须关闭").isFalse();
    }

    @Test
    void claimLostDuringSettlementThrowsInsteadOfReturningUserCancellation() {
        ClaimToken token = claim("owner-lost");
        RunStore guarded = spy(this.store);
        doReturn(true).when(guarded).isWritePermitted(anyString(), any(ClaimToken.class), anyString());
        when(this.fake.redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                anyList(), any(Object[].class))).thenReturn(List.of(0L, "CLAIM_LOST"));

        assertThatThrownBy(() -> guarded.isExecutionCompletedWithLedger(
                RUN_ID, pending(), "result", 1L, "inst-d", false, token))
                .as("CLAIM_LOST 不是用户取消，必须抛状态不可用")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("CLAIM_LOST");
    }

    private String rawPending() {
        Object raw = this.fake.redis.opsForHash().get(this.store.pendingKey(RUN_ID), TOOL_CALL_ID);
        return raw == null ? null : raw.toString();
    }

    private String rawToolClaim() {
        Object raw = this.fake.redis.opsForHash().get(this.store.claimKey(RUN_ID), TOOL_CALL_ID);
        return raw == null ? null : raw.toString();
    }

    private ClaimToken claim(String owner) {
        LeaseService.Lease lease = this.leases.acquireFenced(ClaimCoordinator.claimKey(CONVERSATION),
                ClaimCoordinator.claimFenceKey(CONVERSATION), CLAIM_TTL, owner).lease();
        return new ClaimToken(owner, lease.epoch(), Instant.now().plus(CLAIM_TTL));
    }

    private void takeoverClaim(String oldOwner, String newOwner) {
        String claimKey = ClaimCoordinator.claimKey(CONVERSATION);
        this.leases.heldLease(claimKey, oldOwner).ifPresent(lease -> {
            this.leases.stopDriving(lease);
            this.leases.release(lease);
        });
        claim(newOwner);
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName("start_publish");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private static PendingToolCall settled(String resultText) {
        PendingToolCall settled = new PendingToolCall();
        settled.setToolCallId(TOOL_CALL_ID);
        settled.setName("start_publish");
        settled.setKind(PendingToolCall.KIND_CONFIRM);
        settled.setStatus(PendingToolCall.EXECUTED);
        settled.setExecuted(true);
        settled.setExecutedBy("inst-d");
        settled.setResultText(resultText);
        settled.setResolvedAtMs(System.currentTimeMillis());
        return settled;
    }
}
