package com.example.configmgr.seed;

import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.PrecheckReferenceIndexService;
import com.example.configmgr.job.service.StaleJobRecoveryRunner;
import com.example.configmgr.masterdata.repo.ProjectRepository;
import com.example.configmgr.masterdata.repo.RegionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSeedRunnerTest {

    private RegionRepository regionRepository;
    private ProjectRepository projectRepository;
    private ConfigDefinitionRepository definitionRepository;
    private DefinitionService definitionService;
    private ConfigDataRowRepository dataRowRepository;
    private SeedLock seedLock;
    private SeedStatus seedStatus;
    private PrecheckReferenceIndexService referenceIndexService;
    private DataSeedRunner runner;

    @BeforeEach
    void setUp() {
        this.regionRepository = mock(RegionRepository.class);
        this.projectRepository = mock(ProjectRepository.class);
        this.definitionRepository = mock(ConfigDefinitionRepository.class);
        this.definitionService = mock(DefinitionService.class);
        this.dataRowRepository = mock(ConfigDataRowRepository.class);
        this.seedLock = mock(SeedLock.class);
        this.seedStatus = new SeedStatus();
        this.referenceIndexService = mock(PrecheckReferenceIndexService.class);
        this.runner = new DataSeedRunner(this.regionRepository, this.projectRepository, this.definitionRepository,
                this.definitionService, this.dataRowRepository, this.seedLock, this.seedStatus,
                this.referenceIndexService);
        when(this.regionRepository.existsByCode(anyString())).thenReturn(true);
        when(this.projectRepository.existsByCode(anyString())).thenReturn(true);
        when(this.definitionRepository.existsByCode(anyString())).thenReturn(true);
    }

    @Test
    void startupReferenceIndexCleanupRunsAfterSeedLockInsideCriticalSection() {
        this.runner.run(null);

        var ordered = inOrder(this.seedLock, this.referenceIndexService);
        ordered.verify(this.seedLock).lock(SeedLock.SEED_LOCK);
        ordered.verify(this.referenceIndexService).clearStaleJobIndexes();
    }

    @Test
    void dataSeedRunnerOrderIsLaterThanStaleJobRecoveryRunner() {
        Order staleOrder = StaleJobRecoveryRunner.class.getAnnotation(Order.class);
        Order seedOrder = DataSeedRunner.class.getAnnotation(Order.class);
        int stale = staleOrder == null ? Ordered.LOWEST_PRECEDENCE : staleOrder.value();
        int seed = seedOrder == null ? Ordered.LOWEST_PRECEDENCE : seedOrder.value();

        assertThat(stale).isEqualTo(0);
        assertThat(seed).isGreaterThan(stale);
    }

    @Test
    void isBusinessRowsCompleteBatchesRowLookupsAndSkipsWhenAllPresent() {
        List<ConfigDataRow> expected = HtaxBusinessData.rows();
        assertThat(expected).hasSize(23);
        List<ConfigDataRow> globalRows = expected.stream().filter(row -> row.getScopeKey() == null).toList();
        List<ConfigDataRow> scopedRows = expected.stream().filter(row -> row.getScopeKey() != null).toList();
        when(this.dataRowRepository.findRow(anyString(), anyString(), any(), anyString()))
                .thenReturn(Optional.of(new ConfigDataRow()));
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(anyCollection(), anyCollection()))
                .thenReturn(globalRows);
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIn(
                anyCollection(), anyCollection(), anyCollection())).thenReturn(scopedRows);

        this.runner.run(null);

        verify(this.dataRowRepository, never()).findRow(anyString(), anyString(), any(), anyString());
        verify(this.dataRowRepository, times(1))
                .findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(anyCollection(), anyCollection());
        verify(this.dataRowRepository, times(1))
                .findByDefCodeInAndScopeTypeInAndScopeKeyIn(anyCollection(), anyCollection(), anyCollection());
        verify(this.dataRowRepository, never()).saveAll(anyIterable());
        assertThat(this.seedStatus.stateOf(SeedStatus.Seed.BASE)).isEqualTo(SeedStatus.State.SKIPPED);
    }

    @Test
    void partialMissingRowsAreInsertedAndOutcomeDone() {
        List<ConfigDataRow> expected = HtaxBusinessData.rows();
        List<ConfigDataRow> scopedRows = expected.stream().filter(row -> row.getScopeKey() != null).toList();
        ConfigDataRow globalRow = expected.stream().filter(row -> row.getScopeKey() == null).findFirst().orElseThrow();
        List<ConfigDataRow> missing = expected.stream()
                .filter(row -> row == scopedRows.getFirst() || row == scopedRows.get(1) || row == globalRow)
                .toList();
        List<ConfigDataRow> presentScopedRows = scopedRows.stream()
                .filter(row -> row != scopedRows.getFirst() && row != scopedRows.get(1))
                .toList();
        List<ConfigDataRow> saved = new ArrayList<>();
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(anyCollection(), anyCollection()))
                .thenReturn(List.of());
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIn(
                anyCollection(), anyCollection(), anyCollection())).thenReturn(presentScopedRows);
        when(this.dataRowRepository.saveAll(anyIterable())).thenAnswer(invocation -> {
            Iterable<ConfigDataRow> rows = invocation.getArgument(0);
            rows.forEach(saved::add);
            return saved;
        });

        this.runner.run(null);

        verify(this.dataRowRepository, never()).findRow(anyString(), anyString(), any(), anyString());
        verify(this.dataRowRepository, times(1)).saveAll(anyIterable());
        assertThat(keys(saved)).containsExactlyElementsOf(keys(missing));
        assertThat(this.seedStatus.stateOf(SeedStatus.Seed.BASE)).isEqualTo(SeedStatus.State.DONE);
    }

    @Test
    void emptyDatabaseInsertsAllRowsAndOutcomeDone() {
        List<ConfigDataRow> expected = HtaxBusinessData.rows();
        List<ConfigDataRow> saved = new ArrayList<>();
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(anyCollection(), anyCollection()))
                .thenReturn(List.of());
        when(this.dataRowRepository.findByDefCodeInAndScopeTypeInAndScopeKeyIn(
                anyCollection(), anyCollection(), anyCollection())).thenReturn(List.of());
        when(this.dataRowRepository.saveAll(anyIterable())).thenAnswer(invocation -> {
            Iterable<ConfigDataRow> rows = invocation.getArgument(0);
            rows.forEach(saved::add);
            return saved;
        });

        this.runner.run(null);

        verify(this.dataRowRepository, times(1)).saveAll(anyIterable());
        assertThat(keys(saved)).containsExactlyElementsOf(keys(expected));
        assertThat(this.seedStatus.stateOf(SeedStatus.Seed.BASE)).isEqualTo(SeedStatus.State.DONE);
    }

    private static List<String> keys(Iterable<ConfigDataRow> rows) {
        List<String> keys = new ArrayList<>();
        for (ConfigDataRow row : rows) {
            keys.add(row.getDefCode() + "\u0000" + row.getScopeType() + "\u0000"
                    + row.getScopeKey() + "\u0000" + row.getRowKey());
        }
        return keys;
    }
}
