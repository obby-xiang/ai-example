package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * runner 共享键清理的顺序与半失败语义（复审边界 2）。
 *
 * <p>危险形态是"anchor 还在、beat 已失效"：对端看到 anchor-only ⇒ {@code STALE} ⇒ 可能给已完成/已撤销的
 * 作业留下不可撤销的 ERROR issue 与取消标志。因此 {@code endRunner} 按 beat → anchor 顺序写代次围栏的
 * 结束 tombstone（{@code REVOKED|-1|…}，TTL 为 runner 活跃 TTL），并且：
 * <ul>
 * <li>beat 结束标记写失败 ⇒ 提前返回，<b>不</b>清理 anchor（两键保留原活值 = {@code ALIVE}，对端不判死）；</li>
 * <li>beat 已写墓碑、anchor 结束标记写失败 ⇒ 按值撤销 beat 墓碑并<b>补写一次短 TTL beat</b>，
 *     把最坏情形退化为"一个判死窗后才可能判死"（有界延迟），而不是立刻按 STALE 误杀；</li>
 * <li>补写仍是短 TTL，不引入永久豁免或无限 TTL；两键最终都过期后共享态归零为 {@code ABSENT}。</li>
 * </ul>
 *
 * <p>另含 {@link AsyncJobExecutor} 的清理隔离用例：{@code endRunner} / {@code clear} / {@code unregister}
 * 任一项抛 {@link RuntimeException} 都不得跳过后续项，也不得让异常逃出 {@code execute}。
 */
class JobHeartbeatCleanupOrderTest {

    private static final long JOB_ID = 3L;

    private static final Duration DEAD_WINDOW = Duration.ofSeconds(90);

    private final MutableClock clock = new MutableClock(System.currentTimeMillis());

    private final FakeJobRedis shared = new FakeJobRedis(this.clock);

    private final JobRepository jobRepository = mock(JobRepository.class);
    private final JobTerminalWriter terminalWriter = mock(JobTerminalWriter.class);
    private final JobCancellationRegistry cancellationRegistry = mock(JobCancellationRegistry.class);
    private final ValidationIssueRepository issueRepository = mock(ValidationIssueRepository.class);
    private final JobHeartbeatRegistry heartbeatRegistry = mock(JobHeartbeatRegistry.class);
    private final ExportJobRunner exportJobRunner = mock(ExportJobRunner.class);
    private final PrecheckJobRunner precheckJobRunner = mock(PrecheckJobRunner.class);
    private final ImportJobRunner importJobRunner = mock(ImportJobRunner.class);
    private final PublishJobRunner publishJobRunner = mock(PublishJobRunner.class);

    private final JobHeartbeatRegistry runner = registry();
    private final JobHeartbeatRegistry peer = registry();

    private final JobWatchdog peerWatchdog = new JobWatchdog(this.jobRepository, this.peer,
            this.terminalWriter, this.cancellationRegistry, this.issueRepository,
            new AppProperties(), this.clock);

    private final String beatKey = JobHeartbeatRegistry.BEAT_PREFIX + JOB_ID;
    private final String anchorKey = JobHeartbeatRegistry.RUNNER_ACTIVE_PREFIX + JOB_ID;

    @BeforeEach
    void oneRunningJob() {
        when(this.jobRepository.findByStatusIn(any())).thenReturn(List.of(runningJob()));
        JobRepository.CancelState inFlight = mock(JobRepository.CancelState.class);
        when(inFlight.getStatus()).thenReturn(Job.JobStatus.RUNNING);
        when(this.jobRepository.findCancelStateById(JOB_ID)).thenReturn(java.util.Optional.of(inFlight));
    }

    @AfterEach
    void stopTickers() {
        this.runner.stopTicker();
        this.peer.stopTicker();
    }

    // ── 顺序：先 beat、后 anchor ─────────────────────────────────────────────

    @Test
    void endRunnerWritesBeatEndMarkerBeforeAnchor() {
        this.runner.beginRunner(JOB_ID);
        this.shared.generationWrites.clear();

        this.runner.endRunner(JOB_ID);

        assertThat(this.shared.get(this.beatKey)).startsWith("REVOKED|-1|");
        assertThat(this.shared.get(this.anchorKey)).startsWith("REVOKED|-1|");
        assertThat(this.shared.generationWrites)
                .filteredOn(write -> write.value().startsWith("REVOKED|-1|"))
                .extracting(FakeJobRedis.GenerationWrite::key)
                .as("先写 beat 结束标记、后写 anchor（anchor-only 才是误杀形态）")
                .containsExactly(this.beatKey, this.anchorKey);
        assertThat(this.shared.generationWrites)
                .filteredOn(write -> write.value().startsWith("REVOKED|-1|"))
                .extracting(FakeJobRedis.GenerationWrite::ttl)
                .as("两处结束 tombstone 的 TTL 都是 runner 活跃 TTL")
                .containsExactly(this.runner.runnerActiveTtl(), this.runner.runnerActiveTtl());
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .as("两键都是结束墓碑 ⇒ 对端读作 ABSENT（等价旧的键已删除终态）")
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ABSENT);
    }

    @Test
    void revokeRunnerWritesMonotonicRevocationTombstones() {
        this.runner.beginRunner(JOB_ID);
        this.shared.deleteAttempts.clear();

        this.runner.revokeRunner(JOB_ID);

        // 当前口径：撤销写 REVOKED 墓碑（代次围栏），不再删除键；之后即使本代存活也不能重建 beat/anchor
        assertThat(this.shared.get(this.beatKey)).startsWith("REVOKED|");
        assertThat(this.shared.get(this.anchorKey)).startsWith("REVOKED|");
    }

    @Test
    void endRunnerDoesNotTouchForeignRunnerKeys() {
        String foreignValue = "runner-other-host-pid4242-abcdef";
        this.shared.seed(this.anchorKey, foreignValue, this.runner.runnerActiveTtl());
        this.shared.seed(this.beatKey, foreignValue, this.runner.beatTtl());

        this.runner.endRunner(JOB_ID);

        // 本代没有 runner 登记 ⇒ generationPrefix 为 null：不写结束墓碑、不撤销、不改外进程 TTL
        assertThat(this.shared.generationWrites)
                .as("没有本代 generation 围栏 ⇒ 不得写任何结束墓碑")
                .isEmpty();
        assertThat(this.shared.get(this.beatKey))
                .as("外进程 beat 原值不变")
                .isEqualTo(foreignValue);
        assertThat(this.shared.get(this.anchorKey))
                .as("外进程 anchor 原值不变")
                .isEqualTo(foreignValue);
        assertThat(this.shared.ttl(this.beatKey))
                .as("外进程 beat TTL 不变")
                .isEqualTo(this.runner.beatTtl());
        assertThat(this.shared.ttl(this.anchorKey))
                .as("外进程 anchor TTL 不变")
                .isEqualTo(this.runner.runnerActiveTtl());
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .as("外进程心跳仍被读作 ALIVE，本代 endRunner 不得改变共享判定")
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ALIVE);
    }

    // ── 半失败 ①：beat 结束标记写失败 ⇒ 保留 anchor（两键都在 = ALIVE）──────────

    @Test
    void beatEndMarkerWriteFailureKeepsBothKeysAndPeerSeesAlive() {
        this.runner.beginRunner(JOB_ID);
        this.shared.failGenerationWriteOf(this.beatKey);

        assertThatCode(() -> this.runner.endRunner(JOB_ID)).doesNotThrowAnyException();

        assertThat(this.shared.get(this.beatKey))
                .as("beat 结束标记写失败：保留原活值，不写 REVOKED 墓碑")
                .isNotNull()
                .doesNotStartWith("REVOKED|");
        assertThat(this.shared.ttl(this.beatKey))
                .as("beat 仍是原短 TTL")
                .isEqualTo(this.runner.beatTtl());
        assertThat(this.shared.get(this.anchorKey))
                .as("不得清理 anchor（anchor-only 才是误杀形态）")
                .isNotNull()
                .doesNotStartWith("REVOKED|");
        assertThat(this.shared.ttl(this.anchorKey))
                .as("anchor 仍是原 runner 活跃 TTL")
                .isEqualTo(this.runner.runnerActiveTtl());
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ALIVE);
    }

    // ── 半失败 ②：anchor 结束标记写失败 ⇒ 撤销墓碑并补写短 TTL beat ───────────

    @Test
    void anchorEndMarkerWriteFailureRearmsShortBeatInsteadOfImmediateStale() {
        this.runner.beginRunner(JOB_ID);
        this.shared.failGenerationWriteOf(this.anchorKey);

        this.runner.endRunner(JOB_ID);

        assertThat(this.shared.generationWrites)
                .filteredOn(write -> this.beatKey.equals(write.key())
                        && write.value().startsWith("REVOKED|-1|"))
                .as("beat 先按现行契约写成 REVOKED|-1| 结束墓碑，TTL 为 runner 活跃 TTL")
                .singleElement()
                .satisfies(write -> assertThat(write.ttl()).isEqualTo(this.runner.runnerActiveTtl()));
        assertThat(this.shared.get(this.beatKey))
                .as("grace 补写已撤销 beat 墓碑，恢复为活值")
                .isNotNull()
                .doesNotStartWith("REVOKED|");
        assertThat(this.shared.ttl(this.beatKey))
                .as("补写用短 TTL（不是无限豁免）")
                .isEqualTo(this.runner.beatTtl());
        assertThat(this.shared.get(this.anchorKey))
                .as("anchor 结束标记写失败：保留原活值")
                .isNotNull()
                .doesNotStartWith("REVOKED|");
        assertThat(this.shared.ttl(this.anchorKey))
                .as("anchor 仍是原 runner 活跃 TTL")
                .isEqualTo(this.runner.runnerActiveTtl());
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ALIVE);

        this.clock.advance(this.runner.beatTtl().plusSeconds(1));
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .as("有界延迟：短 TTL beat 过期而 anchor 仍在 ⇒ 一个判死窗后才退化为 STALE")
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.STALE);

        this.clock.advance(this.runner.runnerActiveTtl().plusSeconds(1));
        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .as("anchor 也过期后共享态最终归零为 ABSENT")
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ABSENT);
    }

    @Test
    void peerWatchdogDoesNotKillJobRightAfterHalfFailedEndRunner() {
        this.runner.beginRunner(JOB_ID);
        this.shared.failGenerationWriteOf(this.anchorKey);
        this.runner.endRunner(JOB_ID);

        assertThat(this.peer.readSharedBeat(JOB_ID, DEAD_WINDOW.toMillis()).state())
                .as("anchor 结束标记写失败、短 TTL beat 已补写：peer 仍读到 ALIVE（真正半失败前提）")
                .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ALIVE);

        this.peerWatchdog.scan();

        verify(this.terminalWriter, never())
                .complete(any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any());
        verify(this.issueRepository, never()).save(any());
        assertThat(this.peerWatchdog.metrics().get("judgedDeadTotal")).isEqualTo(0L);
    }

    // ── AsyncJobExecutor：清理三阶段逐项隔离 ────────────────────────────────

    @Test
    void endRunnerFailureKeepsCleanupOrderAndUnregisters() {
        Job job = runningJob();
        AsyncJobExecutor executor = executor();
        doThrow(new RuntimeException("endRunner boom")).when(this.heartbeatRegistry).endRunner(JOB_ID);

        assertThatCode(() -> executor.execute(job)).doesNotThrowAnyException();

        InOrder order = inOrder(this.heartbeatRegistry, this.cancellationRegistry);
        order.verify(this.heartbeatRegistry).endRunner(JOB_ID);
        order.verify(this.heartbeatRegistry).clear(JOB_ID);
        order.verify(this.cancellationRegistry).unregister(JOB_ID);
    }

    @Test
    void clearFailureDoesNotSkipUnregister() {
        Job job = runningJob();
        AsyncJobExecutor executor = executor();
        doThrow(new RuntimeException("clear boom")).when(this.heartbeatRegistry).clear(JOB_ID);

        assertThatCode(() -> executor.execute(job)).doesNotThrowAnyException();

        verify(this.heartbeatRegistry).endRunner(JOB_ID);
        verify(this.heartbeatRegistry).clear(JOB_ID);
        verify(this.cancellationRegistry).unregister(JOB_ID);
    }

    @Test
    void unregisterFailureDoesNotEscapeExecute() {
        Job job = runningJob();
        AsyncJobExecutor executor = executor();
        doThrow(new RuntimeException("unregister boom")).when(this.cancellationRegistry).unregister(JOB_ID);

        assertThatCode(() -> executor.execute(job)).doesNotThrowAnyException();

        verify(this.heartbeatRegistry).endRunner(JOB_ID);
        verify(this.heartbeatRegistry).clear(JOB_ID);
        verify(this.cancellationRegistry).unregister(JOB_ID);
    }

    // ───────────────────────── helpers ─────────────────────────

    private AsyncJobExecutor executor() {
        return new AsyncJobExecutor(this.exportJobRunner, this.precheckJobRunner,
                this.importJobRunner, this.publishJobRunner, this.cancellationRegistry, this.heartbeatRegistry);
    }

    /** 当前构造器把时钟固定为 systemUTC；用例用反射注入可变时钟，让 TTL 边界可确定推进。 */
    private JobHeartbeatRegistry registry() {
        JobHeartbeatRegistry created = new JobHeartbeatRegistry(this.shared.redis, "redis",
                new AppProperties(), this.jobRepository, this.cancellationRegistry);
        ReflectionTestUtils.setField(created, "clock", this.clock);
        return created;
    }

    private Job runningJob() {
        Job job = new Job();
        job.setId(JOB_ID);
        job.setTaskId(30L);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.RUNNING);
        job.setProgress(1);
        job.setTotal(10);
        job.setStartedAt(LocalDateTime.now());
        job.setCreatedAt(LocalDateTime.now());
        return job;
    }

    private static final class MutableClock extends Clock {

        private long current;

        private MutableClock(long current) {
            this.current = current;
        }

        private void advance(Duration duration) {
            this.current += duration.toMillis();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(this.current);
        }
    }
}
