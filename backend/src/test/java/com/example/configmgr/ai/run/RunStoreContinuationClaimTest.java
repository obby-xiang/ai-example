package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 前端结局 continuation 认领事实：跨实例唯一、60s stale 才可接管、释放只匹配 dispatchId。
 */
class RunStoreContinuationClaimTest {

    private static final String SESSION = "s-continuation-claim";

    private static final String RUN_ID = TestRunIds.of(SESSION, "continuation-claim");

    private static final String CALL_ID = "call-claim";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final RunStore first = new RunStore(this.fake.redis, this.properties);

    private final RunStore second = new RunStore(this.fake.redis, this.properties);

    @Test
    void twoInstancesClaimingSameEntryOnlyOneWins() throws Exception {
        seedFrontendResult(null, 0L);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<RunStore.ContinuationClaim>> futures = new ArrayList<>();
            for (RunStore store : List.of(this.first, this.second)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return store.claimContinuation(RUN_ID, CALL_ID, "dispatch-" + System.nanoTime(),
                            System.currentTimeMillis(), null);
                }));
            }
            start.countDown();
            List<RunStore.ContinuationClaimOutcome> outcomes = new ArrayList<>();
            for (Future<RunStore.ContinuationClaim> future : futures) {
                outcomes.add(future.get().outcome());
            }
            assertThat(outcomes).as("两个实例同时认领只有一个 WON")
                    .containsExactlyInAnyOrder(RunStore.ContinuationClaimOutcome.WON,
                            RunStore.ContinuationClaimOutcome.ALREADY_CLAIMED);
        }
        finally {
            pool.shutdownNow();
        }
    }

    @Test
    void freshActiveClaimIsNotTakenOverButStaleActiveClaimIs() {
        long now = System.currentTimeMillis();
        seedFrontendResult("old-dispatch", now);
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationId())
                .as("fixture 前提：认领字段必须可持久化读回").isEqualTo("old-dispatch");
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "new-dispatch", now, null)
                .outcome()).isEqualTo(RunStore.ContinuationClaimOutcome.ALREADY_CLAIMED);

        seedFrontendResult("old-dispatch", now - 61_000L);
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "new-dispatch", now, null).outcome())
                .as("仅活跃认领可在 stale 后被接管").isEqualTo(RunStore.ContinuationClaimOutcome.WON);
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationId()).isEqualTo("new-dispatch");
    }

    @Test
    void consumedEntryIsNeverReclaimableEvenWhenStale() {
        long now = System.currentTimeMillis();
        seedFrontendResult("old-dispatch", now, "old-dispatch", now - 61_000L);

        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "new-dispatch", now, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.CONSUMED);
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationId()).isEqualTo("old-dispatch");
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationConsumedId())
                .isEqualTo("old-dispatch");
    }

    @Test
    void consumeOnlyMatchesOwningDispatchAndSurvivesRelease() {
        long now = System.currentTimeMillis();
        seedFrontendResult(null, 0L);
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-1", now, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.WON);

        assertThat(this.first.consumeContinuation(RUN_ID, CALL_ID, "dispatch-2", now)).isFalse();
        assertThat(this.first.consumeContinuation(RUN_ID, CALL_ID, "dispatch-1", now)).isTrue();
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationConsumedId())
                .isEqualTo("dispatch-1");

        assertThat(this.first.releaseContinuation(RUN_ID, CALL_ID, "dispatch-1")).isTrue();
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationConsumedId())
                .as("释放活跃认领不得清 consumed").isEqualTo("dispatch-1");
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-2", now + 61_000L, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.CONSUMED);
    }

    @Test
    void releaseOnlyMatchesOwningDispatch() {
        seedFrontendResult(null, 0L);
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-1", System.currentTimeMillis(), null)
                .outcome()).isEqualTo(RunStore.ContinuationClaimOutcome.WON);

        assertThat(this.first.releaseContinuation(RUN_ID, CALL_ID, "dispatch-2")).isFalse();
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationId()).isEqualTo("dispatch-1");

        assertThat(this.first.releaseContinuation(RUN_ID, CALL_ID, "dispatch-1")).isTrue();
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationId()).isNull();
    }

    @Test
    void onlyFrontendOutcomesCanBeClaimed() {
        PendingToolCall pending = pending();
        pending.setStatus(PendingToolCall.PENDING);
        this.first.putPending(RUN_ID, pending);

        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-1", System.currentTimeMillis(), null)
                .outcome()).isEqualTo(RunStore.ContinuationClaimOutcome.UNAVAILABLE);
    }

    @Test
    void claimWriteGateRejectsBeforeLuaWhenSessionClaimLost() {
        LeaseService leases = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
                "inst-claim");
        ConversationFactStore facts = mock(ConversationFactStore.class);
        when(facts.ownerAccess(SESSION)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
        ClaimCoordinator claims = new ClaimCoordinator(leases, facts, System::currentTimeMillis);
        RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(1L, 101L);
        try {
            ClaimToken token = claims.tryClaim(new ClaimRequest(SESSION, RUN_ID, "continuation", "owner-1"))
                    .orElseThrow();
            RunStore store = new RunStore(this.fake.redis, this.properties, leases);
            seedFrontendResult(store, null, 0L);
            // 会话 claim 已释放/失配：Java 组合写门必须在此之前拒绝，且不得执行 Lua。
            assertThat(claims.release(SESSION, token)).isTrue();
            int scriptsBefore = this.fake.scriptBodies.size();

            RunStore.ContinuationClaim result = store.claimContinuation(RUN_ID, CALL_ID, "dispatch-1",
                    System.currentTimeMillis(), token);

            assertThat(result.outcome()).isEqualTo(RunStore.ContinuationClaimOutcome.STALE);
            assertThat(this.fake.scriptBodies).as("Java 组合写门失败必须在 Lua 执行前拒绝")
                    .hasSize(scriptsBefore);
            assertThat(store.pendingRaw(RUN_ID, CALL_ID).getContinuationId()).isNull();
        }
        finally {
            scope.close();
        }
    }

    @Test
    void notStartedActiveClaimCanBeReleasedAndReclaimed() {
        long now = System.currentTimeMillis();
        seedFrontendResult(null, 0L);
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-1", now, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.WON);
        assertThat(this.first.releaseContinuation(RUN_ID, CALL_ID, "dispatch-1")).isTrue();
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-2", now, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.WON);
    }

    @Test
    void startedEntryCannotBeReleasedOrReclaimedEvenWhenStale() {
        long now = System.currentTimeMillis();
        seedFrontendResult(null, 0L);
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-1", now, null).outcome())
                .isEqualTo(RunStore.ContinuationClaimOutcome.WON);
        assertThat(this.first.startContinuation(RUN_ID, List.of(CALL_ID), "dispatch-1", now, null).isStarted())
                .isTrue();

        assertThat(this.first.releaseContinuation(RUN_ID, CALL_ID, "dispatch-1")).isFalse();
        assertThat(this.first.claimContinuation(RUN_ID, CALL_ID, "dispatch-2", now + 61_000L, null).outcome())
                .as("started 后 stale 也不得重新认领").isEqualTo(RunStore.ContinuationClaimOutcome.STARTED);
        assertThat(this.first.pendingRaw(RUN_ID, CALL_ID).getContinuationStartedId()).isEqualTo("dispatch-1");
    }

    @Test
    void startGateIsAtomicAndIdempotent() {
        long now = System.currentTimeMillis();
        seedFrontendResultWithId("call-a", "dispatch-1");
        seedFrontendResultWithId("call-b", "dispatch-2");

        assertThat(this.first.startContinuation(RUN_ID, List.of("call-a", "call-b"), "dispatch-1", now, null)
                .outcome()).isEqualTo(RunStore.ContinuationStartOutcome.NOT_OWNER);
        assertThat(this.first.pendingRaw(RUN_ID, "call-a").hasContinuationStarted())
                .as("整批失败不得部分写入").isFalse();

        assertThat(this.first.startContinuation(RUN_ID, List.of("call-a"), "dispatch-1", now, null).isStarted())
                .isTrue();
        assertThat(this.first.startContinuation(RUN_ID, List.of("call-a"), "dispatch-1", now, null).isStarted())
                .as("同 dispatch 写门幂等").isTrue();
    }

    private void seedFrontendResultWithId(String toolCallId, String continuationId) {
        PendingToolCall pending = pending();
        pending.setToolCallId(toolCallId);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(continuationId);
        pending.setContinuationAtMs(System.currentTimeMillis());
        this.first.putPending(RUN_ID, pending);
    }

    private void seedFrontendResult(RunStore store, String continuationId, long continuationAtMs) {
        seedFrontendResult(store, continuationId, continuationAtMs, null, 0L);
    }

    private void seedFrontendResult(RunStore store, String continuationId, long continuationAtMs,
                                    String consumedId, long consumedAtMs) {
        PendingToolCall pending = pending();
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setContinuationId(continuationId);
        pending.setContinuationAtMs(continuationAtMs);
        pending.setContinuationConsumedId(consumedId);
        pending.setContinuationConsumedAtMs(consumedAtMs);
        store.putPending(RUN_ID, pending);
    }

    private void seedFrontendResult(String continuationId, long continuationAtMs) {
        seedFrontendResult(this.first, continuationId, continuationAtMs);
    }

    private void seedFrontendResult(String continuationId, long continuationAtMs, String consumedId,
                                    long consumedAtMs) {
        seedFrontendResult(this.first, continuationId, continuationAtMs, consumedId, consumedAtMs);
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL_ID);
        pending.setName("generative_form");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setArguments("{}");
        return pending;
    }
}
