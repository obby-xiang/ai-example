package com.example.configmgr.job.service;

import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.job.entity.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrecheckStagingConsumerTest {

    @Mock
    private ConfigStagingRowRepository stagingRowRepository;
    @Mock
    private AppProperties appProperties;
    @Mock
    private AppProperties.Job jobProperties;
    @Mock
    private JobProgressService progressService;
    @Mock
    private JobCancellationRegistry cancellationRegistry;
    @Mock
    private ManagedEntityReleaser entityReleaser;

    private PrecheckStagingConsumer consumer;

    @BeforeEach
    void setUp() {
        lenient().when(appProperties.getJob()).thenReturn(jobProperties);
        lenient().when(jobProperties.getBatchSize()).thenReturn(2);
        lenient().when(jobProperties.getDemoBatchDelayMs()).thenReturn(0);
        consumer = new PrecheckStagingConsumer(stagingRowRepository, appProperties, progressService,
                cancellationRegistry, entityReleaser);
    }

    @Test
    void consumeUpdatesSameItemProgressAndReadsEachPageOnce() {
        Job job = job(11L, 22L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(3L);
        ConfigStagingRow first = row(1L);
        ConfigStagingRow second = row(2L);
        ConfigStagingRow third = row(3L);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 2))).thenReturn(List.of(first, second));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 2L, PageRequest.of(0, 2))).thenReturn(List.of(third));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 3L, PageRequest.of(0, 2))).thenReturn(List.of());
        when(progressService.isItemUpdated(101L, 2, 3)).thenReturn(true);
        when(progressService.isItemUpdated(101L, 3, 3)).thenReturn(true);

        PrecheckStagingConsumer.ConsumeResult result = consumer.consume(job,
                List.of(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L)), 0, 3);

        assertThat(result.outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.COMPLETED);
        assertThat(result.processedRows()).isEqualTo(3);
        assertThat(result.progress()).containsExactly(new PrecheckStagingConsumer.ItemProgress("A", 101L, 3, 3));
        verify(progressService).isItemUpdated(101L, 2, 3);
        verify(progressService).isItemUpdated(101L, 3, 3);
        verify(progressService).snapshot(11L, 2, 3);
        verify(progressService).snapshot(11L, 3, 3);
        verify(progressService, org.mockito.Mockito.times(2)).snapshot(eq(11L), anyInt(), anyInt());
        verify(progressService, never()).startItem(anyLong(), any());
        verify(entityReleaser).detachAll(List.of(first, second));
        verify(entityReleaser).detachAll(List.of(third));
    }

    @Test
    void consumeSnapshotsIncludeNonStagedBaselineAndFullTaskTotal() {
        Job job = job(11L, 22L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(5L);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 2))).thenReturn(List.of(row(1L), row(2L)));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 2L, PageRequest.of(0, 2))).thenReturn(List.of(row(3L), row(4L)));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 4L, PageRequest.of(0, 2))).thenReturn(List.of(row(5L)));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 5L, PageRequest.of(0, 2))).thenReturn(List.of());
        when(progressService.isItemUpdated(101L, 2, 5)).thenReturn(true);
        when(progressService.isItemUpdated(101L, 4, 5)).thenReturn(true);
        when(progressService.isItemUpdated(101L, 5, 5)).thenReturn(true);

        PrecheckStagingConsumer.ConsumeResult result = consumer.consume(job,
                List.of(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L)), 5, 15);

        assertThat(result.outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.COMPLETED);
        assertThat(result.processedRows()).isEqualTo(10);
        assertThat(result.progress()).containsExactly(new PrecheckStagingConsumer.ItemProgress("A", 101L, 5, 5));
        verify(progressService).isItemUpdated(101L, 2, 5);
        verify(progressService).isItemUpdated(101L, 4, 5);
        verify(progressService).isItemUpdated(101L, 5, 5);
        verify(progressService).snapshot(11L, 7, 15);
        verify(progressService).snapshot(11L, 9, 15);
        verify(progressService).snapshot(11L, 10, 15);
        verify(progressService, never()).snapshot(11L, 2, 10);
    }

    @Test
    void consumeKeepsBaselineAcrossItemsAndUsesTaskTotalForEverySnapshot() {
        Job job = job(11L, 22L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(3L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "B")).thenReturn(1L);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 2))).thenReturn(List.of(row(1L, "A"), row(2L, "A")));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 2L, PageRequest.of(0, 2))).thenReturn(List.of(row(3L, "A")));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 3L, PageRequest.of(0, 2))).thenReturn(List.of());
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "B", 0L, PageRequest.of(0, 2))).thenReturn(List.of(row(4L, "B")));
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "B", 4L, PageRequest.of(0, 2))).thenReturn(List.of());
        when(progressService.isItemUpdated(101L, 2, 3)).thenReturn(true);
        when(progressService.isItemUpdated(101L, 3, 3)).thenReturn(true);
        when(progressService.isItemUpdated(102L, 1, 1)).thenReturn(true);

        PrecheckStagingConsumer.ConsumeResult result = consumer.consume(job,
                List.of(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L),
                        new PrecheckStagingConsumer.PrecheckItemRef("B", 102L)), 4, 8);

        assertThat(result.outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.COMPLETED);
        assertThat(result.processedRows()).isEqualTo(8);
        assertThat(result.progress()).containsExactly(
                new PrecheckStagingConsumer.ItemProgress("A", 101L, 3, 3),
                new PrecheckStagingConsumer.ItemProgress("B", 102L, 1, 1));
        verify(progressService).snapshot(11L, 6, 8);
        verify(progressService).snapshot(11L, 7, 8);
        verify(progressService).snapshot(11L, 8, 8);
    }

    @Test
    void consumeStopsOnCancellationWithoutConsumingLaterItems() {
        Job job = job(11L, 22L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(2L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "B")).thenReturn(1L);
        when(cancellationRegistry.isCancelled(11L)).thenReturn(false, true);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 2))).thenReturn(List.of(row(1L), row(2L)));

        PrecheckStagingConsumer.ConsumeResult result = consumer.consume(job,
                List.of(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L),
                        new PrecheckStagingConsumer.PrecheckItemRef("B", 102L)), 0, 3);

        assertThat(result.outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.CANCELLED);
        assertThat(result.processedRows()).isEqualTo(2);
        assertThat(result.progress()).hasSize(1);
        verify(stagingRowRepository, never()).findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                eq(22L), eq("B"), anyLong(), any());
    }

    @Test
    void consumeReturnsFailedDefCodeOnReadFailure() {
        Job job = job(11L, 22L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(1L);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 2))).thenThrow(new IllegalStateException("db down"));

        PrecheckStagingConsumer.ConsumeResult result = consumer.consume(job,
                List.of(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L)), 4, 9);

        assertThat(result.outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.FAILED);
        assertThat(result.processedRows()).isEqualTo(4);
        assertThat(result.failedDefCode()).isEqualTo("A");
    }

    private static Job job(Long id, Long taskId) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.PRECHECK);
        return job;
    }

    private static ConfigStagingRow row(Long id) {
        return row(id, "A");
    }

    private static ConfigStagingRow row(Long id, String defCode) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setId(id);
        row.setTaskId(22L);
        row.setDefCode(defCode);
        return row;
    }
}
