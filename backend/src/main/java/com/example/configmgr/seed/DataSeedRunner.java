package com.example.configmgr.seed;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.job.service.PrecheckReferenceIndexService;
import com.example.configmgr.masterdata.entity.Project;
import com.example.configmgr.masterdata.entity.Region;
import com.example.configmgr.masterdata.repo.ProjectRepository;
import com.example.configmgr.masterdata.repo.RegionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataSeedRunner implements ApplicationRunner {

    private final RegionRepository regionRepository;
    private final ProjectRepository projectRepository;
    private final ConfigDefinitionRepository definitionRepository;
    private final DefinitionService definitionService;
    private final ConfigDataRowRepository dataRowRepository;
    private final SeedLock seedLock;
    private final SeedStatus seedStatus;
    private final PrecheckReferenceIndexService referenceIndexService;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        this.seedStatus.markRunning(SeedStatus.Seed.BASE);
        this.seedLock.lock(SeedLock.SEED_LOCK);
        // 锁内重新查询候选，清理其他作业遗留临时索引；执行顺序晚于 StaleJobRecoveryRunner。
        this.referenceIndexService.clearStaleJobIndexes();
        boolean regionsComplete = isRegionsComplete();
        boolean projectsComplete = isProjectsComplete();
        boolean definitionsComplete = isDefinitionsComplete();
        boolean businessRowsComplete = isBusinessRowsComplete();
        boolean complete = regionsComplete && projectsComplete && definitionsComplete && businessRowsComplete;
        SeedStatus.State outcome = complete ? SeedStatus.State.SKIPPED : SeedStatus.State.DONE;
        markAfterCommit(SeedStatus.Seed.BASE, outcome,
                complete ? "all base seed units already exist" : "base seed missing units filled");
        log.info("Base seed finished outcome={} regionsComplete={} projectsComplete={} definitionsComplete={} businessRowsComplete={}",
                outcome, regionsComplete, projectsComplete, definitionsComplete, businessRowsComplete);
    }

    private void markAfterCommit(SeedStatus.Seed seed, SeedStatus.State state, String detail) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            this.seedStatus.mark(seed, state, detail);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                seedStatus.mark(seed, state, detail);
            }

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    seedStatus.markFailed(seed, new IllegalStateException("Seed transaction rolled back (status=" + status + ")"));
                }
            }
        });
    }

    private boolean isRegionsComplete() {
        List<Region> missing = List.of(
                region("HE", "华东区"), region("HS", "华南区"),
                region("HB", "华北区"), region("XN", "西南区")
        ).stream().filter(region -> !regionRepository.existsByCode(region.getCode())).toList();
        regionRepository.saveAll(missing);
        return CollectionUtils.isEmpty(missing);
    }

    private boolean isProjectsComplete() {
        List<Project> missing = List.of(
                project("HE-P001", "上海智慧园区", "HE"),
                project("HE-P002", "杭州数字工厂", "HE"),
                project("HS-P001", "广州南沙项目", "HS"),
                project("HS-P002", "深圳湾科技园", "HS"),
                project("HB-P001", "北京朝阳总部", "HB"),
                project("XN-P001", "成都天府新区", "XN"),
                project("XN-P002", "重庆两江新区", "XN")
        ).stream().filter(project -> !projectRepository.existsByCode(project.getCode())).toList();
        projectRepository.saveAll(missing);
        return CollectionUtils.isEmpty(missing);
    }

    private boolean isDefinitionsComplete() {
        boolean complete = true;
        for (ConfigDefinition definition : HtaxCatalog.definitions()) {
            if (!definitionRepository.existsByCode(definition.getCode())) {
                definitionService.save(definition);
                complete = false;
            }
        }
        return complete;
    }

    private boolean isBusinessRowsComplete() {
        List<ConfigDataRow> expected = HtaxBusinessData.rows();
        List<String> defCodes = expected.stream().map(ConfigDataRow::getDefCode).distinct().toList();
        List<String> scopeTypes = expected.stream().map(ConfigDataRow::getScopeType).distinct().toList();
        List<String> scopeKeys = expected.stream().map(ConfigDataRow::getScopeKey)
                .filter(Objects::nonNull).distinct().toList();
        boolean hasNullScopeKey = expected.stream().anyMatch(row -> row.getScopeKey() == null);
        Set<RowIdentity> present = new HashSet<>();
        if (hasNullScopeKey) {
            for (ConfigDataRow row : this.dataRowRepository
                    .findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(defCodes, scopeTypes)) {
                present.add(RowIdentity.of(row));
            }
        }
        if (CollectionUtils.isNotEmpty(scopeKeys)) {
            for (ConfigDataRow row : this.dataRowRepository
                    .findByDefCodeInAndScopeTypeInAndScopeKeyIn(defCodes, scopeTypes, scopeKeys)) {
                present.add(RowIdentity.of(row));
            }
        }
        List<ConfigDataRow> missing = expected.stream()
                .filter(row -> !present.contains(RowIdentity.of(row)))
                .toList();
        if (CollectionUtils.isNotEmpty(missing)) {
            this.dataRowRepository.saveAll(missing);
        }
        return CollectionUtils.isEmpty(missing);
    }

    private record RowIdentity(String defCode, String scopeType, String scopeKey, String rowKey) {

        private static RowIdentity of(ConfigDataRow row) {
            return new RowIdentity(row.getDefCode(), row.getScopeType(), row.getScopeKey(), row.getRowKey());
        }
    }

    private Region region(String code, String name) {
        Region region = new Region();
        region.setCode(code);
        region.setName(name);
        return region;
    }

    private Project project(String code, String name, String regionCode) {
        Project project = new Project();
        project.setCode(code);
        project.setName(name);
        project.setRegionCode(regionCode);
        return project;
    }
}
