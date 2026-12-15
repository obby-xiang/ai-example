package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportJobInput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RecoveryCoordinator.execute 的真实租约、组合写门与归档权限回归。
 */
class RecoveryCoordinatorExecuteAuthorityTest {

    private static final String SESSION = "s-exec-authority";

    private static final String OLD_RUN = TestRunIds.of(SESSION, "old-exec");

    private static final String TURN = "turn-exec";

    private static final String CARD = "tool:call-1";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private AuthorityFixture fixture;

    @BeforeEach
    void setUp() {
        this.fixture = new AuthorityFixture();
    }

    @AfterEach
    void tearDown() {
        this.fixture.close();
    }

    @Test
    void oldRunLeaseHeldElsewhereReturnsClaimHeldWithoutResolveJobArchiveOrClaim() {
        LeaseService.AcquireResult held = this.fixture.otherLeases.acquireFenced(
                this.fixture.memory.runLeaseKey(OLD_RUN), this.fixture.memory.fenceKey(OLD_RUN),
                Duration.ofSeconds(30));
        assertThat(held.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        assertThat(this.fixture.jobs).hasValue(0);
        assertThat(this.fixture.archived).isEmpty();
        assertThat(this.fixture.memory.pendingRaw(OLD_RUN, "call-1").getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.otherLeases.heldEpoch(this.fixture.memory.runLeaseKey(OLD_RUN))).isPositive();
        verify(this.fixture.tools, never()).resolvePending(anyString(), any(Prompt.class),
                any(PendingToolCall.class));
        verify(this.fixture.tools, never()).resolvePending(anyString(), any(Prompt.class),
                any(PendingToolCall.class), any());
    }

    @Test
    void realApproveSettlementHoldsOldLeaseClaimArchivesAndDispatchesNewRunLease() {
        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("APPROVED");
        assertThat(result.newRunId()).isNotBlank().isNotEqualTo(OLD_RUN);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.fixture.oldEpoch.get()).isPositive();
        assertThat(this.fixture.oldClaimFence.get()).isPositive();
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");
        assertThat(this.fixture.archived).allSatisfy(candidate -> {
            assertThat(candidate.runId()).isEqualTo(OLD_RUN);
            assertThat(candidate.runEpoch()).isEqualTo(this.fixture.oldEpoch.get());
            assertThat(candidate.claimFence()).isEqualTo(this.fixture.oldClaimFence.get());
        });

        assertThat(this.fixture.drives).hasSize(1);
        assertThat(this.fixture.driveCalls).hasValue(0);
        String newRunId = result.newRunId();
        String newLeaseKey = this.fixture.memory.runLeaseKey(newRunId);
        long newLeaseEpoch = this.fixture.memory.heldRunEpoch(newRunId);
        assertThat(newLeaseEpoch).isPositive();
        ArgumentCaptor<LeaseService.Lease> drivenLease = ArgumentCaptor.forClass(LeaseService.Lease.class);
        ArgumentCaptor<TenantUser> drivenIdentity = ArgumentCaptor.forClass(TenantUser.class);
        verify(this.fixture.leases, atLeastOnce()).markDriving(drivenLease.capture(),
                any(BooleanSupplier.class), drivenIdentity.capture());
        assertThat(drivenLease.getAllValues())
                .anyMatch(lease -> lease.key().equals(newLeaseKey) && lease.epoch() == newLeaseEpoch);
        assertThat(drivenIdentity.getAllValues()).contains(new TenantUser(TENANT, USER));
        assertThat(this.fixture.memory.get(newRunId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isPositive();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNotNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNotNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isPositive();

        this.fixture.drives.getFirst().run();

        assertThat(this.fixture.driveCalls).hasValue(1);
        assertThat(this.fixture.newEpoch.get()).isPositive().isNotEqualTo(this.fixture.oldEpoch.get());
        assertThat(this.fixture.newClaimFence.get()).isEqualTo(this.fixture.oldClaimFence.get());
        ArgumentCaptor<LeaseService.Lease> stoppedLease = ArgumentCaptor.forClass(LeaseService.Lease.class);
        verify(this.fixture.leases, atLeastOnce()).stopDriving(stoppedLease.capture());
        assertThat(stoppedLease.getAllValues())
                .anyMatch(lease -> lease.key().equals(newLeaseKey) && lease.epoch() == newLeaseEpoch);
        ArgumentCaptor<LeaseService.Lease> releasedLease = ArgumentCaptor.forClass(LeaseService.Lease.class);
        verify(this.fixture.leases, atLeastOnce()).release(releasedLease.capture());
        assertThat(releasedLease.getAllValues())
                .anyMatch(lease -> lease.key().equals(newLeaseKey) && lease.epoch() == newLeaseEpoch);
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
    }

    @Test
    void newRunLeaseHeldElsewhereSettlesOldOnceThenRetryDrivesSameNewRunOnlyOnce() {
        String newRunId = expectedNewRunId();
        LeaseService.AcquireResult held = this.fixture.otherLeases.acquireFenced(
                this.fixture.memory.runLeaseKey(newRunId), this.fixture.memory.fenceKey(newRunId),
                Duration.ofSeconds(30));
        assertThat(held.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

        RecoveryExecutionResult blocked = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(blocked.outcome()).isEqualTo("CLAIM_HELD");
        assertThat(blocked.code()).isNull();
        assertThat(blocked.runId()).isEqualTo(OLD_RUN);
        assertThat(blocked.newRunId()).isEqualTo(newRunId);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.fixture.memory.get(newRunId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");
        assertThat(this.fixture.otherLeases.heldEpoch(this.fixture.memory.runLeaseKey(newRunId))).isPositive();

        this.fixture.otherLeases.release(held.lease());
        RecoveryExecutionResult retried = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(retried.outcome()).isEqualTo("APPROVED");
        assertThat(retried.newRunId()).isEqualTo(newRunId);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.archived).hasSize(2);
        assertThat(this.fixture.drives).hasSize(1);
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isPositive();
        this.fixture.drives.getFirst().run();
        assertThat(this.fixture.driveCalls).hasValue(1);
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
    }

    @Test
    void fenceAdvancedBeforeSettlementSkipsResolveJobArchiveAndReleasesOwnedLease() {
        this.fixture.memory.seedFence(OLD_RUN, 999L);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("WRITE_GATE_REJECTED");
        assertThat(this.fixture.jobs).hasValue(0);
        assertThat(this.fixture.archived).isEmpty();
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.memory.pendingRaw(OLD_RUN, "call-1").getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
        verify(this.fixture.tools, never()).resolvePending(anyString(), any(Prompt.class),
                any(PendingToolCall.class), any());
    }

    @Test
    void executorRejectionCleansBothRunsLeasesAndRetryDoesNotRepeatOldTool() {
        this.fixture.rejectFirstDrive = true;

        RecoveryExecutionResult rejected = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(rejected.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(rejected.code()).isEqualTo("DRIVE_EXECUTOR_UNAVAILABLE");
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        String newRunId = expectedNewRunId();
        assertThat(this.fixture.memory.get(newRunId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(newRunId))).isNull();
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");

        RecoveryExecutionResult retried = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(retried.outcome()).isEqualTo("APPROVED");
        assertThat(retried.newRunId()).isEqualTo(newRunId);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.archived).hasSize(2);
        assertThat(this.fixture.drives).hasSize(1);
        this.fixture.drives.getFirst().run();
        assertThat(this.fixture.driveCalls).hasValue(1);
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
    }

    @Test
    void newRunLeaseUnavailableKeepsOldRunIdAndReportsNewRunId() {
        String newRunId = expectedNewRunId();
        doReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.UNAVAILABLE, null))
                .when(this.fixture.runs).acquireRunLease(newRunId);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("LEASE_UNAVAILABLE");
        assertThat(result.runId()).isEqualTo(OLD_RUN);
        assertThat(result.newRunId()).isEqualTo(newRunId);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.fixture.memory.get(newRunId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(OLD_RUN))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(newRunId))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
    }

    @Test
    void newRunDriveRenewalFailureCleansBothRunsLeasesAndReturnsUnavailable() {
        String newRunId = expectedNewRunId();
        String newRunLeaseKey = this.fixture.memory.runLeaseKey(newRunId);
        doAnswer(invocation -> {
            LeaseService.Lease lease = invocation.getArgument(0);
            if (newRunLeaseKey.equals(lease.key())) {
                throw new IllegalStateException("new run renew registration failed");
            }
            return invocation.callRealMethod();
        }).when(this.fixture.leases).markDriving(any(LeaseService.Lease.class),
                any(BooleanSupplier.class), any(TenantUser.class));

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isNull();
        assertThat(result.runId()).isEqualTo(OLD_RUN);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.fixture.memory.get(newRunId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(OLD_RUN))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(newRunLeaseKey)).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
    }

    @Test
    void driveRenewalRegistrationFailureReturnsUnavailableAndCleansOldLeaseAndClaim() {
        doThrow(new IllegalStateException("renew registration failed"))
                .when(this.fixture.leases).markDriving(any(LeaseService.Lease.class),
                        any(BooleanSupplier.class), any(TenantUser.class));

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isNull();
        assertThat(result.runId()).isEqualTo(OLD_RUN);
        assertThat(result.newRunId()).isNull();
        assertThat(this.fixture.jobs).hasValue(0);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.archived).isEmpty();
        assertThat(this.fixture.memory.pendingRaw(OLD_RUN, "call-1").getStatus())
                .isEqualTo(PendingToolCall.PENDING);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(OLD_RUN))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
        ArgumentCaptor<LeaseService.Lease> stopped = ArgumentCaptor.forClass(LeaseService.Lease.class);
        verify(this.fixture.leases, atLeastOnce()).stopDriving(stopped.capture());
        assertThat(stopped.getAllValues()).anyMatch(lease ->
                lease.key().equals(this.fixture.memory.runLeaseKey(OLD_RUN)) && lease.epoch() > 0L);
        verify(this.fixture.tools, never()).resolvePending(anyString(), any(Prompt.class),
                any(PendingToolCall.class), any());
    }

    @Test
    void approvedNewRunPersistsLeaseEpochVisibleOnStoreReRead() {
        this.fixture.memory.setDeepCopySnapshot(true);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        assertThat(result.outcome()).isEqualTo("APPROVED");
        String newRunId = result.newRunId();
        assertThat(newRunId).isNotBlank();

        this.fixture.drives.getFirst().run();

        long newEpoch = this.fixture.newEpoch.get();
        assertThat(newEpoch).isPositive();
        RunSnapshot persisted = this.fixture.runs.get(newRunId);
        assertThat(persisted).as("新 run 持久化快照必须可被 store.get 重读").isNotNull();
        assertThat(persisted.getRunEpoch())
                .as("持久化快照 runEpoch 必须等于新租约 epoch（修复前为 0，finishSuccess 重读即丢失）")
                .isEqualTo(newEpoch);
    }

    @Test
    void approvedNewRunRealBeginFinalizingAcceptsPersistedRunEpoch() throws Exception {
        String port = System.getProperty("ai.test.redis.port");
        Assumptions.assumeTrue(port != null && !port.isBlank(),
                "NOT_RUN: 未提供 -Dai.test.redis.port（隔离 Redis 端口 6391）");
        assertThat(port.trim()).isNotEqualTo("6379");
        this.fixture.memory.setDeepCopySnapshot(true);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        assertThat(result.outcome()).isEqualTo("APPROVED");
        String newRunId = result.newRunId();
        this.fixture.drives.getFirst().run();
        long newEpoch = this.fixture.newEpoch.get();
        long claimFence = this.fixture.newClaimFence.get();
        assertThat(newEpoch).isPositive();
        assertThat(claimFence).isPositive();
        RunSnapshot persisted = this.fixture.runs.get(newRunId);
        assertThat(persisted).isNotNull();

        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1",
                Integer.parseInt(port.trim()));
        LettuceConnectionFactory factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        String runsKey = ConversationFactStore.runsKey(SESSION);
        String countKey = ConversationFactStore.runCountKey(SESSION);
        List<String> keys = List.of(
                ConversationFactStore.metaKey(SESSION), ConversationFactStore.guardKey(SESSION),
                ClaimCoordinator.claimKey(SESSION),
                RedisConversationEventStore.runKey(SESSION, newRunId),
                RedisConversationEventStore.runStateKey(SESSION, newRunId),
                RedisConversationEventStore.fenceKey(SESSION, newRunId),
                RedisConversationEventStore.leaseKey(SESSION, newRunId),
                RedisConversationEventStore.terminalAttemptKey(SESSION, newRunId),
                runsKey, countKey);
        try {
            redis.delete(keys);
            Map<String, String> meta = new LinkedHashMap<>();
            meta.put("tenantId", String.valueOf(TENANT));
            meta.put("userId", String.valueOf(USER));
            meta.put("schemaVersion", "1");
            meta.put("expiresAt", String.valueOf(System.currentTimeMillis() + 600_000L));
            meta.put("runVersion", "1");
            meta.put("activeRunId", newRunId);
            meta.put("runStatus", RunSnapshot.RUNNING);
            redis.opsForHash().putAll(ConversationFactStore.metaKey(SESSION), meta);
            redis.opsForValue().set(ClaimCoordinator.claimKey(SESSION), claimFence + "|claim-owner",
                    Duration.ofMinutes(5));
            redis.opsForValue().set(RedisConversationEventStore.runKey(SESSION, newRunId),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(persisted), Duration.ofMinutes(5));
            redis.opsForValue().set(RedisConversationEventStore.runStateKey(SESSION, newRunId),
                    RunSnapshot.RUNNING, Duration.ofMinutes(5));
            redis.opsForValue().set(RedisConversationEventStore.fenceKey(SESSION, newRunId),
                    String.valueOf(claimFence), Duration.ofMinutes(5));
            redis.opsForValue().set(RedisConversationEventStore.leaseKey(SESSION, newRunId),
                    newEpoch + "|inst-a", Duration.ofMinutes(5));
            redis.opsForZSet().add(runsKey, newRunId, persisted.getCreatedAtMs());
            redis.expire(runsKey, Duration.ofMinutes(5));
            redis.opsForValue().set(countKey, "1", Duration.ofMinutes(5));

            TerminalCommit terminalCommit = new TerminalCommit(redis, Clock.systemUTC());
            String terminalEventId = "terminal:" + newRunId + ":DONE";
            long ttl = terminalCommit.beginFinalizing(SESSION, newRunId, persisted.getRunEpoch(), claimFence,
                    "claim-owner", "inst-a", terminalEventId, "DONE", 1L);

            assertThat(ttl).as("真实 TerminalCommit.beginFinalizing 必须接受持久化 runEpoch").isPositive();
            assertThat(redis.opsForHash().get(RedisConversationEventStore.terminalAttemptKey(SESSION, newRunId),
                    "runEpoch")).isEqualTo(String.valueOf(newEpoch));
        } finally {
            redis.delete(keys);
            factory.destroy();
        }
    }

    @Test
    void newRunSnapshotWriteGateRejectionLeavesNoSideEffectsAndDoesNotDispatch() {
        String newRunId = expectedNewRunId();
        // 新 run 的 fence 已越过本进程租约 epoch：组合写门在 run 租约侧拒写。
        this.fixture.memory.seedFence(newRunId, 999L);

        RecoveryExecutionResult result = this.fixture.coordinator.execute(SESSION, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isNull();
        assertThat(result.runId()).isEqualTo(OLD_RUN);
        assertThat(this.fixture.jobs).hasValue(1);
        assertThat(this.fixture.drives).isEmpty();
        assertThat(this.fixture.driveCalls).hasValue(0);
        assertThat(this.fixture.memory.get(OLD_RUN).getStatus()).isEqualTo(RunSnapshot.DONE);
        RunSnapshot newRun = this.fixture.memory.get(newRunId);
        assertThat(newRun.getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(newRun.getRunEpoch()).as("写门拒绝后快照无写入副作用").isZero();
        assertThat(this.fixture.archived).extracting(ConversationEventCandidate::kind)
                .containsExactly("tool_start", "tool_result");
        assertThat(this.fixture.memory.heldRunEpoch(OLD_RUN)).isZero();
        assertThat(this.fixture.memory.heldRunEpoch(newRunId)).isZero();
        assertThat(this.fixture.runs.claimFor(OLD_RUN)).isNull();
        assertThat(this.fixture.runs.claimFor(newRunId)).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(OLD_RUN))).isNull();
        assertThat(this.fixture.fake.redis.opsForValue().get(this.fixture.memory.runLeaseKey(newRunId))).isNull();
        assertThat(this.fixture.renewScheduler.activeCount()).isZero();
        ArgumentCaptor<LeaseService.Lease> driven = ArgumentCaptor.forClass(LeaseService.Lease.class);
        verify(this.fixture.leases, atLeastOnce()).markDriving(driven.capture(), any(BooleanSupplier.class),
                any(TenantUser.class));
        assertThat(driven.getAllValues())
                .noneMatch(lease -> lease.key().equals(this.fixture.memory.runLeaseKey(newRunId)));
        verify(this.fixture.runs).save(any(RunSnapshot.class), any(ClaimToken.class));
    }

    private static String expectedNewRunId() {
        return SESSION + "." + UUID.nameUUIDFromBytes(
                ("b3d-f:" + OLD_RUN + ":" + CARD).getBytes(StandardCharsets.UTF_8));
    }

    private static final class AuthorityFixture {

        private final RequestContextUtils.SafeCloseable scope;

        private final FakeLeaseRedis fake = new FakeLeaseRedis();

        private final AiProperties properties = new AiProperties();

        private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

        private final LeaseService leases;

        private final LeaseService otherLeases;

        private final InMemoryRunStore memory = new InMemoryRunStore();

        private final RunStore runs;

        private final ConversationFactStore facts = mock(ConversationFactStore.class);

        private final ClaimCoordinator claims;

        private final SpToolCallingManager tools = mock(SpToolCallingManager.class);

        private final ResilientChatService chat;

        private final RecoveryCoordinator coordinator;

        private final AtomicInteger jobs = new AtomicInteger();

        private final AtomicInteger driveCalls = new AtomicInteger();

        private final AtomicLong oldEpoch = new AtomicLong();

        private final AtomicLong newEpoch = new AtomicLong();

        private final AtomicLong oldClaimFence = new AtomicLong();

        private final AtomicLong newClaimFence = new AtomicLong();

        private final AtomicReference<TurnFact> turnRef = new AtomicReference<>(originalTurn());

        private final AtomicReference<PendingCardFact> cardRef = new AtomicReference<>(card(PendingStatus.PENDING));

        private final List<Runnable> drives = new ArrayList<>();

        private final List<ConversationEventCandidate> archived = new ArrayList<>();

        private final Map<String, SseChatEmitter> emitters = new LinkedHashMap<>();

        private final AtomicInteger createCalls = new AtomicInteger();

        private volatile boolean rejectFirstDrive;

        private AuthorityFixture() {
            this.scope = RequestContextUtils.useContext(TENANT, USER);
            this.leases = spy(new LeaseService(this.fake.redis, this.properties, this.renewScheduler, "inst-a"));
            this.otherLeases = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
                    "inst-b");
            this.memory.useLeaseFacility(this.leases);
            this.memory.setDeepCopyPending(true);
            this.memory.save(run(RunSnapshot.SUSPENDED));
            this.advanceCounter(OLD_RUN, 2);
            this.runs = spy(this.memory);
            // InMemoryRunStore 未覆写两参写门重载：替身按真实 RunStore 公开写门判定 + 内存落库建模。
            doAnswer(invocation -> {
                RunSnapshot snapshot = invocation.getArgument(0);
                ClaimToken claim = invocation.getArgument(1);
                if (!this.memory.isWritePermitted(snapshot.getRunId(), claim, "run snapshot")) {
                    return false;
                }
                this.memory.save(snapshot);
                return true;
            }).when(this.runs).save(any(RunSnapshot.class), any(ClaimToken.class));
            this.claims = new ClaimCoordinator(this.leases, this.facts, System::currentTimeMillis);
            when(this.facts.ownerAccess(SESSION)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
            when(this.facts.load(SESSION)).thenAnswer(invocation -> snapshot(this.turnRef.get()));
            when(this.facts.currentEpoch(SESSION)).thenReturn(3L);
            when(this.facts.listPendingFacts(SESSION)).thenAnswer(invocation -> List.of(this.cardRef.get()));
            when(this.facts.replaceTurn(eq(SESSION), any(TurnFact.class), any(ClaimToken.class)))
                    .thenAnswer(invocation -> {
                        this.turnRef.set(invocation.getArgument(1));
                        return 4L;
                    });
            when(this.facts.closeCard(eq(SESSION), eq(CARD), any(PendingStatus.class), eq(3L), eq(3),
                    any(ClaimToken.class))).thenAnswer(invocation -> {
                        PendingStatus status = invocation.getArgument(2);
                        this.cardRef.set(new PendingCardFact(CARD, "TOOL", OLD_RUN, TURN, 1, 3, status,
                                null, "call-1", Instant.now().toEpochMilli()));
                        return 4L;
                    });
            doAnswer(invocation -> {
                if (this.createCalls.incrementAndGet() == 1) {
                    return invocation.callRealMethod();
                }
                throw new IllegalStateException("new run already exists");
            }).when(this.runs).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                    anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
            when(this.tools.recoveryPrompt(anyString(), anyString())).thenReturn(new Prompt("recovery"));
            when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class),
                    nullable(ExportJobInput.class))).thenAnswer(invocation -> {
                        this.jobs.incrementAndGet();
                        PendingToolCall pending = invocation.getArgument(2);
                        ClaimToken claim = this.runs.claimFor(OLD_RUN);
                        long epoch = this.memory.heldRunEpoch(OLD_RUN);
                        assertThat(claim).as("resolvePending 时必须持有旧 run 会话 claim").isNotNull();
                        assertThat(epoch).as("resolvePending 时必须持有旧 run lease").isPositive();
                        this.oldEpoch.set(epoch);
                        this.oldClaimFence.set(claim.fence());
                        pending.setOutcome(ToolOutcome.OK.wire());
                        pending.setExecuted(true);
                        pending.setExecutedBy("inst-a");
                        SseChatEmitter out = emitterFor(OLD_RUN);
                        out.toolStart(pending);
                        out.toolResult(pending, false, "job-result");
                        return "job-result";
                    });
            this.chat = mock(ResilientChatService.class, invocation -> {
                String method = invocation.getMethod().getName();
                if ("buildProjection".equals(method)) {
                    return new ModelProjection("", List.of(), List.of());
                }
                if ("emitterFor".equals(method)) {
                    return emitterFor(invocation.getArgument(0));
                }
                if ("driveResumed".equals(method)) {
                    this.driveCalls.incrementAndGet();
                    String runId = invocation.getArgument(0);
                    ClaimToken claim = this.runs.claimFor(runId);
                    long epoch = this.memory.heldRunEpoch(runId);
                    assertThat(claim).as("driveResumed 时必须持有新 run 会话 claim").isNotNull();
                    assertThat(epoch).as("driveResumed 时必须持有新 run lease").isPositive();
                    this.newEpoch.set(epoch);
                    this.newClaimFence.set(claim.fence());
                    return null;
                }
                return null;
            });
            this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                    RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
            this.coordinator.setDriveExecutor(task -> {
                if (this.rejectFirstDrive) {
                    this.rejectFirstDrive = false;
                    throw new RejectedExecutionException("saturated");
                }
                this.drives.add(task);
            });
            injectTerminalKernel(this.coordinator);
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId("call-1");
            pending.setName("start_export");
            pending.setKind(PendingToolCall.KIND_BACKEND);
            pending.setArguments("{}");
            pending.setStatus(PendingToolCall.PENDING);
            this.memory.putPending(OLD_RUN, pending);
        }

        private void advanceCounter(String runId, int times) {
            for (int i = 0; i < times; i++) {
                LeaseService.AcquireResult acquired = this.leases.acquireFenced(
                        this.memory.runLeaseKey(runId), this.memory.fenceKey(runId), Duration.ofSeconds(30));
                if (acquired.lease() != null) {
                    this.leases.release(acquired.lease());
                }
            }
        }

        private void injectTerminalKernel(RecoveryCoordinator target) {
            ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);
            when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                    anyString())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                    invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3), Map.of()));
            when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                    anyString(), anyMap())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                    invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(5)));
            ReflectionTestUtils.setField(target, "terminalKernel", kernel);
        }

        private ConversationTerminalKernel.Result fakeCommit(RunSnapshot run, ClaimToken claim, String status,
                                                             TurnFact finalTurn,
                                                             Map<String, PendingStatus> overrides) {
            if (!this.runs.isWritePermitted(run.getRunId(), claim, "recovery terminal")) {
                return ConversationTerminalKernel.Result.unavailable();
            }
            long heldEpoch = this.memory.heldRunEpoch(run.getRunId());
            if (heldEpoch <= 0L || run.getRunEpoch() != heldEpoch) {
                return ConversationTerminalKernel.Result.unavailable();
            }
            run.setStatus(status);
            this.memory.save(run);
            if (Objects.equals(OLD_RUN, run.getRunId())) {
                this.turnRef.set(finalTurn);
                PendingCardFact current = this.cardRef.get();
                PendingStatus target = switch (status) {
                    case RunSnapshot.DONE -> PendingStatus.APPROVED;
                    case RunSnapshot.EXPIRED -> PendingStatus.EXPIRED;
                    default -> PendingStatus.CANCELLED;
                };
                PendingStatus cardStatus = overrides.getOrDefault(current.cardId(), target);
                this.cardRef.set(new PendingCardFact(current.cardId(), current.type(), current.runId(),
                        current.turnId(), current.schemaVersion(), current.version(), cardStatus,
                        cardStatus.name(), current.toolCallId(), current.createdAtMs()));
            }
            return ConversationTerminalKernel.Result.success();
        }

        private SseChatEmitter emitterFor(String runId) {
            return this.emitters.computeIfAbsent(runId, id -> recordingEmitter(id, this.runs, this.archived));
        }

        private SseChatEmitter recordingEmitter(String runId, RunStore store,
                                               List<ConversationEventCandidate> recorded) {
            ConversationEventStore events = mock(ConversationEventStore.class);
            ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
            ConversationViewSnapshot base = new ConversationViewSnapshot(SESSION, 1L, 0L, OLD_RUN,
                    RunSnapshot.SUSPENDED, List.of(), List.of(), false);
            when(projector.project(SESSION)).thenReturn(base);
            when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            when(events.activeRunEvents(eq(SESSION), eq(runId), anyInt())).thenReturn(List.of());
            when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
                ConversationEventCandidate candidate = invocation.getArgument(0);
                recorded.add(candidate);
                return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                        100L + recorded.size(), candidate.version(), recorded.size(), 0L, false, "{}");
            });
            return new SseChatEmitter(runId, store, events, projector, null);
        }

        private void close() {
            if (this.scope != null) {
                this.scope.close();
            }
        }

        private RunSnapshot run(String status) {
            RunSnapshot run = new RunSnapshot();
            run.setRunId(OLD_RUN);
            run.setTurnId(TURN);
            run.setSessionId(SESSION);
            run.setTenantId(TENANT);
            run.setUserId(USER);
            run.setStatus(status);
            run.setRequestText("请求");
            run.setClientRequestId("req-old");
            run.setCreatedAtMs(1_000L);
            run.setProviderId(7L);
            run.setModelId("model-x");
            run.freezeParams(new RunSnapshot.FrozenParams(null, null, 4096, false));
            return run;
        }

        private static ConversationSnapshot snapshot(TurnFact turn) {
            Instant now = Instant.now();
            return new ConversationSnapshot(SESSION, TENANT, USER, now, now, now, "ACTIVE", 1, 3L,
                    List.of(turn), null, List.of(), false);
        }

        private static TurnFact originalTurn() {
            Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1");
            return new TurnFact(TURN, 1L, 3L, "req-old", Instant.now(), RunSnapshot.DONE, List.of(
                    new MessageFact("m-user", 1L, "user", "FINAL",
                            List.of(new PartFact("p-user", 1, "text", "原始请求"))),
                    new MessageFact("m-assistant", 2L, "assistant", "FINAL",
                            List.of(new PartFact("call-1", 1, "tool_call", "start_export\u0000{}")), metadata)));
        }

        private static PendingCardFact card(PendingStatus status) {
            return new PendingCardFact(CARD, "TOOL", OLD_RUN, TURN, 1, 3, status, null, "call-1",
                    Instant.now().toEpochMilli());
        }
    }
}
