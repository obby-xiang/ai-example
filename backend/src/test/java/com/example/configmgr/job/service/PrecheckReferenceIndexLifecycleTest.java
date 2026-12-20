package com.example.configmgr.job.service;

import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.PrecheckReferenceValueRepository;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.Pageable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class PrecheckReferenceIndexLifecycleTest {

    @Mock private ConfigDataRowRepository dataRowRepository;
    @Mock private PrecheckReferenceValueRepository referenceValueRepository;
    @Mock private JobRepository jobRepository;
    @Mock private JobHeartbeatRegistry heartbeatRegistry;
    private PrecheckReferenceIndexService service;

    @BeforeEach
    void setUp() {
        this.service = new PrecheckReferenceIndexService(this.dataRowRepository,
                this.referenceValueRepository, this.jobRepository, this.heartbeatRegistry,
                org.mockito.Mockito.mock(ManagedEntityReleaser.class));
    }

    @Test
    void clearsStaleIndexesOnlyForMissingJobOrTerminalDeadRunner() {
        when(this.referenceValueRepository.findCandidatesAfterId(eq(0L), any(Pageable.class)))
                .thenReturn(List.of(
                        candidate(1L, 7L), candidate(2L, 7L), candidate(3L, 8L), candidate(4L, 9L),
                        candidate(5L, 10L), candidate(6L, 11L), candidate(7L, 12L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(7L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(7L))
                .thenReturn(Optional.of(state(Job.JobStatus.COMPLETED)));
        when(this.jobRepository.findCancelStateById(8L))
                .thenReturn(Optional.of(state(Job.JobStatus.PENDING)));
        when(this.jobRepository.findCancelStateById(9L)).thenReturn(Optional.empty());
        when(this.jobRepository.findCancelStateById(10L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.jobRepository.findCancelStateById(11L))
                .thenReturn(Optional.of(state(Job.JobStatus.CANCELLED)));
        when(this.jobRepository.findCancelStateById(12L))
                .thenReturn(Optional.of(state(Job.JobStatus.RUNNING)));
        when(this.heartbeatRegistry.isRunnerAlive(7L)).thenReturn(true);
        when(this.heartbeatRegistry.isRunnerAlive(10L)).thenReturn(false);
        when(this.heartbeatRegistry.isRunnerAlive(11L)).thenReturn(false);
        when(this.referenceValueRepository.deleteByIds(anyCollection())).thenAnswer(invocation ->
                ((Collection<?>) invocation.getArgument(0)).size());

        int deleted = this.service.clearStaleJobIndexes();

        assertThat(deleted).isEqualTo(3);
        verify(this.referenceValueRepository).deleteByIds(List.of(4L, 5L, 6L));
        verify(this.heartbeatRegistry, never()).isRunnerAlive(8L);
        verify(this.heartbeatRegistry, never()).isRunnerAlive(12L);
    }

    @Test
    void keepsTerminalJobWhileRunnerAliveThenClearsAfterRunnerExits() {
        when(this.referenceValueRepository.findCandidatesAfterId(eq(0L), any(Pageable.class)))
                .thenReturn(List.of(candidate(1L, 7L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(1L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(7L))
                .thenReturn(Optional.of(state(Job.JobStatus.COMPLETED)));
        when(this.heartbeatRegistry.isRunnerAlive(7L)).thenReturn(true, false);
        when(this.referenceValueRepository.deleteByIds(List.of(1L))).thenReturn(1);

        int aliveRun = this.service.clearStaleJobIndexes();
        int exitedRun = this.service.clearStaleJobIndexes();

        assertThat(aliveRun).isZero();
        assertThat(exitedRun).isEqualTo(1);
        verify(this.referenceValueRepository, times(1)).deleteByIds(List.of(1L));
    }

    @Test
    void keepsCancelledAndFailedJobsWhileRunnerAlive() {
        when(this.referenceValueRepository.findCandidatesAfterId(eq(0L), any(Pageable.class)))
                .thenReturn(List.of(candidate(1L, 21L), candidate(2L, 22L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(2L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(21L))
                .thenReturn(Optional.of(state(Job.JobStatus.CANCELLED)));
        when(this.jobRepository.findCancelStateById(22L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.heartbeatRegistry.isRunnerAlive(21L)).thenReturn(true);
        when(this.heartbeatRegistry.isRunnerAlive(22L)).thenReturn(true);

        int deleted = this.service.clearStaleJobIndexes();

        assertThat(deleted).isZero();
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
    }

    @Test
    void skipsJobWhenHeartbeatStateUnavailableAndLogsWarn(CapturedOutput output) {
        when(this.referenceValueRepository.findCandidatesAfterId(eq(0L), any(Pageable.class)))
                .thenReturn(List.of(candidate(1L, 7L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(1L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(7L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.heartbeatRegistry.isRunnerAlive(7L))
                .thenThrow(new JobHeartbeatRegistry.RunnerActiveStateUnavailableException(7L, "Redis unavailable"));

        int deleted = this.service.clearStaleJobIndexes();

        assertThat(deleted).isZero();
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        assertThat(output.getOut())
                .contains("Precheck reference index cleanup skipped")
                .contains("jobId=7");
    }

    @Test
    void advancesCandidateCursorPastSkippedCandidates() {
        when(this.referenceValueRepository.findCandidatesAfterId(eq(0L), any(Pageable.class)))
                .thenReturn(List.of(candidate(10L, 70L), candidate(20L, 80L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(20L), any(Pageable.class)))
                .thenReturn(List.of(candidate(30L, 90L)));
        when(this.referenceValueRepository.findCandidatesAfterId(eq(30L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(70L))
                .thenReturn(Optional.of(state(Job.JobStatus.PENDING)));
        when(this.jobRepository.findCancelStateById(80L))
                .thenReturn(Optional.of(state(Job.JobStatus.PENDING)));
        when(this.jobRepository.findCancelStateById(90L)).thenReturn(Optional.empty());
        when(this.referenceValueRepository.deleteByIds(List.of(30L))).thenReturn(1);

        int deleted = this.service.clearStaleJobIndexes();

        assertThat(deleted).isEqualTo(1);
        verify(this.referenceValueRepository).findCandidatesAfterId(eq(0L), any(Pageable.class));
        verify(this.referenceValueRepository).findCandidatesAfterId(eq(20L), any(Pageable.class));
        verify(this.referenceValueRepository).findCandidatesAfterId(eq(30L), any(Pageable.class));
        verify(this.referenceValueRepository).deleteByIds(List.of(30L));
    }

    @Test
    void stopsAtInspectionBoundAndWarnsResidual(CapturedOutput output) {
        when(this.jobRepository.findCancelStateById(99L))
                .thenReturn(Optional.of(state(Job.JobStatus.RUNNING)));
        when(this.referenceValueRepository.findCandidatesAfterId(anyLong(), any(Pageable.class)))
                .thenAnswer(invocation -> {
                    long afterId = invocation.getArgument(0);
                    Pageable pageable = invocation.getArgument(1);
                    if (afterId >= 10000L) {
                        return pageable.getPageSize() == 1
                                ? List.of(candidate(10001L, 99L))
                                : List.of();
                    }
                    List<PrecheckReferenceValueRepository.Candidate> page =
                            new ArrayList<>(pageable.getPageSize());
                    long start = afterId + 1;
                    for (int i = 0; i < pageable.getPageSize(); i++) {
                        page.add(candidate(start + i, 99L));
                    }
                    return page;
                });
        ArgumentCaptor<Pageable> pageables = ArgumentCaptor.forClass(Pageable.class);

        int deleted = this.service.clearStaleJobIndexes();

        assertThat(deleted).isZero();
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        verify(this.referenceValueRepository, times(11))
                .findCandidatesAfterId(anyLong(), pageables.capture());
        assertThat(pageables.getAllValues().getLast().getPageSize()).isEqualTo(1);
        verify(this.referenceValueRepository).findCandidatesAfterId(eq(10000L), any(Pageable.class));
        assertThat(output.getOut())
                .contains("Precheck reference index stale cleanup reached inspection bound")
                .contains("inspected=10000");
    }

    @Test
    void clearJobIndexesUsesKeysetBatchesOfAtMostThousand() {
        when(this.referenceValueRepository.findIdsByJobIdAfter(eq(5L), anyLong(), any(Pageable.class)))
                .thenAnswer(invocation -> {
                    long afterId = invocation.getArgument(1);
                    if (afterId == 0L) {
                        return IntStream.rangeClosed(1, 1000).mapToObj(Long::valueOf).toList();
                    }
                    if (afterId == 1000L) {
                        return List.of(1001L, 1002L);
                    }
                    return List.of();
                });
        when(this.referenceValueRepository.countByJobId(5L)).thenReturn(0L);
        when(this.referenceValueRepository.deleteByIds(anyCollection())).thenAnswer(invocation ->
                ((Collection<?>) invocation.getArgument(0)).size());
        ArgumentCaptor<Collection<Long>> deletedBatches = collectionCaptor();
        ArgumentCaptor<Pageable> pageables = ArgumentCaptor.forClass(Pageable.class);

        int deleted = this.service.clearJobIndexes(5L);

        assertThat(deleted).isEqualTo(1002);
        verify(this.referenceValueRepository, times(2)).deleteByIds(deletedBatches.capture());
        assertThat(deletedBatches.getAllValues().getFirst()).hasSize(1000);
        assertThat(deletedBatches.getAllValues().getLast()).containsExactly(1001L, 1002L);
        verify(this.referenceValueRepository, times(3))
                .findIdsByJobIdAfter(eq(5L), anyLong(), pageables.capture());
        assertThat(pageables.getAllValues()).allSatisfy(page ->
                assertThat(page.getPageSize()).isEqualTo(1000));
    }

    @Test
    void clearJobIndexesWarnsWhenResidualRemains(CapturedOutput output) {
        when(this.referenceValueRepository.findIdsByJobIdAfter(eq(5L), anyLong(), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.referenceValueRepository.countByJobId(5L)).thenReturn(2L);

        int deleted = this.service.clearJobIndexes(5L);

        assertThat(deleted).isZero();
        assertThat(output.getOut())
                .contains("Precheck reference index cleanup left residual rows")
                .contains("jobId=5")
                .contains("remaining=2");
    }

    @Test
    void clearTaskIndexesDeletesOnlyWhenAllOtherJobsTerminalAndRunnerExited() {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L, 7L));
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(7L), any(Pageable.class)))
                .thenReturn(List.of(8L));
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(8L), any(Pageable.class)))
                .thenReturn(List.of());
        when(this.jobRepository.findCancelStateById(6L))
                .thenReturn(Optional.of(state(Job.JobStatus.COMPLETED)));
        when(this.jobRepository.findCancelStateById(7L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.jobRepository.findCancelStateById(8L))
                .thenReturn(Optional.of(state(Job.JobStatus.CANCELLED)));
        when(this.heartbeatRegistry.isRunnerAlive(6L)).thenReturn(false);
        when(this.heartbeatRegistry.isRunnerAlive(7L)).thenReturn(false);
        when(this.heartbeatRegistry.isRunnerAlive(8L)).thenReturn(false);
        when(this.referenceValueRepository.findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class)))
                .thenAnswer(invocation -> {
                    long afterId = invocation.getArgument(1);
                    return afterId == 0L ? List.of(11L, 12L) : List.of();
                });
        when(this.referenceValueRepository.countByTaskId(9L)).thenReturn(0L);
        when(this.referenceValueRepository.deleteByIds(List.of(11L, 12L))).thenReturn(2);
        ArgumentCaptor<Pageable> jobPages = ArgumentCaptor.forClass(Pageable.class);

        int deleted = this.service.clearTaskIndexes(9L, 5L);

        assertThat(deleted).isEqualTo(2);
        verify(this.referenceValueRepository).deleteByIds(List.of(11L, 12L));
        verify(this.referenceValueRepository).findIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class));
        verify(this.referenceValueRepository).findIdsByTaskIdAfter(eq(9L), eq(12L), any(Pageable.class));
        verify(this.jobRepository, times(3))
                .findJobIdsByTaskIdAfter(eq(9L), anyLong(), jobPages.capture());
        assertThat(jobPages.getAllValues()).allSatisfy(page ->
                assertThat(page.getPageSize()).isEqualTo(200));
        verify(this.jobRepository, never()).findCancelStateById(5L);
        verify(this.heartbeatRegistry, never()).isRunnerAlive(5L);
        verify(this.heartbeatRegistry).isRunnerAlive(6L);
        verify(this.heartbeatRegistry).isRunnerAlive(7L);
        verify(this.heartbeatRegistry).isRunnerAlive(8L);
    }

    @Test
    void clearTaskIndexesFailsClosedWhenLaterPageBlockedWithoutDeleting() {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L, 7L));
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(7L), any(Pageable.class)))
                .thenReturn(List.of(8L));
        when(this.jobRepository.findCancelStateById(6L))
                .thenReturn(Optional.of(state(Job.JobStatus.COMPLETED)));
        when(this.jobRepository.findCancelStateById(7L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.jobRepository.findCancelStateById(8L))
                .thenReturn(Optional.of(state(Job.JobStatus.RUNNING)));
        when(this.heartbeatRegistry.isRunnerAlive(6L)).thenReturn(false);
        when(this.heartbeatRegistry.isRunnerAlive(7L)).thenReturn(false);

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("jobId=8");

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        verify(this.jobRepository, never()).findCancelStateById(5L);
        verify(this.heartbeatRegistry, never()).isRunnerAlive(8L);
    }

    @Test
    void clearTaskIndexesFailsClosedWhenOtherJobInFlightWithoutDeleting() {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L));
        when(this.jobRepository.findCancelStateById(6L))
                .thenReturn(Optional.of(state(Job.JobStatus.RUNNING)));

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("jobId=6");

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        verify(this.heartbeatRegistry, never()).isRunnerAlive(6L);
    }

    @Test
    void clearTaskIndexesFailsClosedWhenTerminalJobRunnerAlive() {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L));
        when(this.jobRepository.findCancelStateById(6L))
                .thenReturn(Optional.of(state(Job.JobStatus.COMPLETED)));
        when(this.heartbeatRegistry.isRunnerAlive(6L)).thenReturn(true);

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("jobId=6");

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
    }

    @Test
    void clearTaskIndexesFailsClosedWhenHeartbeatUnavailable(CapturedOutput output) {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L));
        when(this.jobRepository.findCancelStateById(6L))
                .thenReturn(Optional.of(state(Job.JobStatus.FAILED)));
        when(this.heartbeatRegistry.isRunnerAlive(6L))
                .thenThrow(new JobHeartbeatRegistry.RunnerActiveStateUnavailableException(6L, "Redis down"));

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("jobId=6");

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        assertThat(output.getOut())
                .contains("Precheck reference index cleanup skipped")
                .contains("Precheck task cleanup blocked")
                .contains("jobId=6");
    }

    @Test
    void clearTaskIndexesFailsClosedWhenOtherJobStateUnavailable(CapturedOutput output) {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(5L, 6L));
        when(this.jobRepository.findCancelStateById(6L))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("jobId=6");

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.heartbeatRegistry, never()).isRunnerAlive(6L);
        assertThat(output.getOut())
                .contains("Precheck reference index cleanup skipped")
                .contains("Precheck task cleanup blocked")
                .contains("jobId=6");
    }

    @Test
    void clearTaskIndexesFailsClosedWhenTaskJobListUnavailable(CapturedOutput output) {
        when(this.jobRepository.findJobIdsByTaskIdAfter(eq(9L), eq(0L), any(Pageable.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> this.service.clearTaskIndexes(9L, 5L))
                .isInstanceOf(PrecheckReferenceIndexService.TaskCleanupBlockedException.class)
                .hasMessageContaining("Task #9")
                .hasCauseInstanceOf(DataAccessResourceFailureException.class);

        verify(this.referenceValueRepository, never())
                .findIdsByTaskIdAfter(eq(9L), anyLong(), any(Pageable.class));
        verify(this.referenceValueRepository, never()).deleteByIds(anyCollection());
        assertThat(output.getOut())
                .contains("Precheck task cleanup blocked; task job state unavailable")
                .contains("taskId=9");
    }

    @Test
    void referenceLookupSourceHasNoDialectJsonBranches() throws Exception {
        Path sourcePath = Path.of("src/main/java/com/example/configmgr/data/repo/ReferenceValueRepository.java");
        if (!Files.isRegularFile(sourcePath)) {
            sourcePath = Path.of("backend/src/main/java/com/example/configmgr/data/repo/ReferenceValueRepository.java");
        }
        String source = Files.readString(sourcePath, StandardCharsets.UTF_8);

        assertThat(source)
                .doesNotContain("REGEXP_SUBSTR")
                .doesNotContain("jsonb_extract_path_text")
                .doesNotContain("String.join")
                .doesNotContain("EntityManager")
                .doesNotContain("Session")
                .contains("findExistingValues");
    }

    private static PrecheckReferenceValueRepository.Candidate candidate(Long id, Long jobId) {
        return new CandidateStub(id, jobId);
    }

    private static JobRepository.CancelState state(Job.JobStatus status) {
        return new CancelStateStub(status);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Collection<Long>> collectionCaptor() {
        return ArgumentCaptor.forClass((Class<Collection<Long>>) (Class<?>) Collection.class);
    }

    private static final class CandidateStub implements PrecheckReferenceValueRepository.Candidate {
        private final Long id;
        private final Long jobId;

        private CandidateStub(Long id, Long jobId) {
            this.id = id;
            this.jobId = jobId;
        }

        @Override
        public Long getId() {
            return this.id;
        }

        @Override
        public Long getJobId() {
            return this.jobId;
        }
    }

    private static final class CancelStateStub implements JobRepository.CancelState {
        private final Job.JobStatus status;

        private CancelStateStub(Job.JobStatus status) {
            this.status = status;
        }

        @Override
        public Job.JobStatus getStatus() {
            return this.status;
        }

        @Override
        public long getCancelVersion() {
            return 0L;
        }
    }
}
