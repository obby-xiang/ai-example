package com.example.configmgr.job.service;

import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.entity.PrecheckReferenceValue;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.repo.PrecheckReferenceValueRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@Import(PersistenceContextBoundsTest.ProbeConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:k31-persistence-bounds;DB_CLOSE_DELAY=-1",
        "spring.data.redis.port=1",
        "app.job.runner-active-store=memory",
        "app.job.watchdog.scan-period=1h",
        "app.job.demo-batch-delay-ms=0",
        "app.job.batch-size=20",
        "app.file.storage-path=./target/k31-persistence-bounds-files"
})
class PersistenceContextBoundsTest {

    @Autowired private TaskService taskService;
    @Autowired private DefinitionService definitionService;
    @Autowired private ConfigDataService configDataService;
    @Autowired private PrecheckReferenceIndexService referenceIndexService;
    @Autowired private PrecheckReferenceValueRepository referenceValueRepository;
    @Autowired private ConfigDataRowRepository dataRowRepository;
    @Autowired private ConfigStagingRowRepository stagingRowRepository;
    @Autowired private JobRepository jobRepository;
    @Autowired private TaskFileRepository taskFileRepository;
    @Autowired private ExcelWriter excelWriter;
    @Autowired private FileStorageService fileStorage;
    @Autowired private PrecheckJobRunner precheckJobRunner;
    @Autowired private PrecheckStagingConsumer precheckStagingConsumer;
    @Autowired private JobProgressService progressService;
    @Autowired private PublishJobRunner publishJobRunner;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ManagedEntityProbe managedEntityProbe;
    @MockitoSpyBean private ManagedEntityReleaser managedEntityReleaser;

    @Test
    void publishedIndexPaginationKeepsManagedTargetEntitiesBounded() throws Exception {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-published");
        Job job = saveJob(task.getId(), Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            ConfigDataRow row = new ConfigDataRow();
            row.setDefCode("BOUND_PUB_TARGET");
            row.setScopeType("GLOBAL");
            row.setRowKey("K" + i);
            row.setDataJson("{\"code\":\"K" + i + "\"}");
            rows.add(row);
        }
        this.dataRowRepository.saveAllAndFlush(rows);
        DetachRecorder recorder = recordReleaser();
        AtomicInteger peakBefore = recorder.beforePeak;

        int indexed = this.referenceIndexService.indexPublishedPair(
                job.getId(), task.getId(), "BOUND_PUB_TARGET", "code");

        assertThat(indexed).isEqualTo(1200);
        assertThat(recorder.events)
                .containsExactly("F", "D", "D", "F", "D", "D", "F", "D", "D");
        assertThat(detachedSizesOf(recorder, ConfigDataRow.class)).containsExactly(500, 500, 200);
        assertThat(detachedSizesOf(recorder, PrecheckReferenceValue.class)).containsExactly(500, 500, 200);
        assertThat(peakBefore.get()).isPositive().isLessThanOrEqualTo(1010);
        assertThat(recorder.afterPeak.get()).isPositive().isLessThanOrEqualTo(510);
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isEqualTo(1200);
    }

    @Test
    void stagedIndexBatchesFlushAndDetachWithinSameTransaction() {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-staged");
        Job job = saveJob(task.getId(), Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        DetachRecorder recorder = recordReleaser();
        TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
        tx.executeWithoutResult(status -> {
            for (int batchIndex = 0; batchIndex < 3; batchIndex++) {
                List<ConfigStagingRow> batch = new ArrayList<>();
                for (int i = 0; i < 50; i++) {
                    int index = batchIndex * 50 + i;
                    batch.add(stagingRow(task.getId(), "BOUND_STAGED_TARGET", "S" + index,
                            "{\"code\":\"S" + index + "\"}"));
                }
                List<ConfigStagingRow> saved = this.stagingRowRepository.saveAll(batch);
                try {
                    this.referenceIndexService.indexStagedRows(job.getId(), task.getId(), saved);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        });

        assertThat(recorder.events)
                .containsExactly("F", "D", "D", "F", "D", "D", "F", "D", "D");
        assertThat(detachedSizesOf(recorder, PrecheckReferenceValue.class)).containsExactly(50, 50, 50);
        assertThat(detachedSizesOf(recorder, ConfigStagingRow.class)).containsExactly(50, 50, 50);
        assertThat(recorder.beforePeak.get()).isPositive().isLessThanOrEqualTo(110);
        assertThat(recorder.afterPeak.get()).isLessThanOrEqualTo(55);
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isEqualTo(150);
        assertThat(this.stagingRowRepository.countByTaskId(task.getId())).isEqualTo(150);
    }

    @Test
    void precheckStagingReferencePaginationKeepsManagedTargetEntitiesBounded() throws Exception {
        ConfigDefinition target = globalDef("BOUND_REF_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("BOUND_REF_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "BOUND_REF_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("BOUND_REF_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        List<ConfigDataRow> existingSourceRows = new ArrayList<>();
        for (int i = 0; i < 260; i++) {
            ConfigDataRow row = new ConfigDataRow();
            row.setDefCode("BOUND_REF_SOURCE");
            row.setScopeType("GLOBAL");
            row.setRowKey("K" + i);
            row.setDataJson("{\"k\":\"K" + i + "\",\"ref\":\"PUB\"}");
            existingSourceRows.add(row);
        }
        this.dataRowRepository.saveAllAndFlush(existingSourceRows);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-precheck");
        this.taskService.selectDefs(task.getId(), List.of("BOUND_REF_SOURCE"));
        List<Map<String, Object>> rows = IntStream.range(0, 260)
                .mapToObj(i -> row("k", "K" + i, "ref", "PUB"))
                .toList();
        upload(task.getId(), source, rows);
        Job job = saveJob(task.getId(), Job.JobType.PRECHECK, Job.JobStatus.PENDING);
        DetachRecorder recorder = recordReleaser();

        this.precheckJobRunner.run(job);

        assertThat(this.jobRepository.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(Job.JobStatus.COMPLETED);
        List<Integer> stagedSizes = detachedSizesOf(recorder, ConfigStagingRow.class);
        assertThat(stagedSizes).containsExactly(
                20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 100, 100, 60,
                20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20, 20);
        long singleDataRows = recorder.singleDetached.stream()
                .filter(ConfigDataRow.class::isInstance).count();
        assertThat(singleDataRows).isEqualTo(260);
        assertThat(recorder.beforePeak.get()).isPositive().isLessThanOrEqualTo(110);
        assertThat(recorder.afterPeak.get()).isLessThanOrEqualTo(115);
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void importPaginationKeepsManagedTargetEntitiesBounded() {
        ConfigDefinition def = globalDef("BOUND_IMPORT_DEF", keyField("code", "编码"));
        this.definitionService.save(def);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-import");
        this.taskService.selectDefs(task.getId(), List.of("BOUND_IMPORT_DEF"));
        List<ConfigStagingRow> staging = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            staging.add(stagingRow(task.getId(), "BOUND_IMPORT_DEF", "I" + i, "{\"code\":\"I" + i + "\"}"));
        }
        this.stagingRowRepository.saveAllAndFlush(staging);
        Job job = saveJob(task.getId(), Job.JobType.PRECHECK, Job.JobStatus.PENDING);
        Long itemId = this.progressService.startItem(job.getId(), "BOUND_IMPORT_DEF");
        DetachRecorder recorder = recordReleaser();
        PrecheckStagingConsumer.ConsumeResult[] resultHolder = new PrecheckStagingConsumer.ConsumeResult[1];
        new TransactionTemplate(this.transactionManager).executeWithoutResult(status ->
                resultHolder[0] = this.precheckStagingConsumer.consume(job,
                        List.of(new PrecheckStagingConsumer.PrecheckItemRef("BOUND_IMPORT_DEF", itemId)), 0, 150));

        assertThat(resultHolder[0].outcome()).isEqualTo(PrecheckStagingConsumer.Outcome.COMPLETED);
        assertThat(detachedSizesOf(recorder, ConfigStagingRow.class))
                .containsExactly(20, 20, 20, 20, 20, 20, 20, 10);
        assertThat(recorder.beforePeak.get()).isPositive().isLessThanOrEqualTo(25);
        assertThat(recorder.afterPeak.get()).isLessThanOrEqualTo(5);
        assertThat(this.stagingRowRepository.countByTaskId(task.getId())).isEqualTo(150);
    }

    @Test
    void publishPaginationKeepsManagedTargetEntitiesBounded() {
        ConfigDefinition def = globalDef("BOUND_PUBLISH_DEF", keyField("code", "编码"));
        this.definitionService.save(def);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-publish");
        this.taskService.selectDefs(task.getId(), List.of("BOUND_PUBLISH_DEF"));
        List<ConfigStagingRow> staging = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            staging.add(stagingRow(task.getId(), "BOUND_PUBLISH_DEF", "P" + i, "{\"code\":\"P" + i + "\"}"));
        }
        this.stagingRowRepository.saveAllAndFlush(staging);
        Job job = saveJob(task.getId(), Job.JobType.PUBLISH, Job.JobStatus.PENDING);
        DetachRecorder recorder = recordReleaser();

        this.publishJobRunner.run(job);

        assertThat(this.jobRepository.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(recorder.events).containsExactly(
                "F", "D", "D", "F", "D", "D", "F", "D", "D", "F", "D", "D",
                "F", "D", "D", "F", "D", "D", "F", "D", "D", "F", "D", "D");
        assertThat(detachedSizesOf(recorder, ConfigDataRow.class))
                .containsExactly(20, 20, 20, 20, 20, 20, 20, 10);
        assertThat(detachedSizesOf(recorder, ConfigStagingRow.class))
                .containsExactly(20, 20, 20, 20, 20, 20, 20, 10);
        assertThat(recorder.beforePeak.get()).isPositive().isLessThanOrEqualTo(45);
        assertThat(recorder.afterPeak.get()).isLessThanOrEqualTo(25);
        assertThat(this.dataRowRepository.countByDefCode("BOUND_PUBLISH_DEF")).isEqualTo(150);
        Long publishedStaging = this.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM config_staging_rows WHERE task_id = ? AND status = 'PUBLISHED'",
                Long.class, task.getId());
        assertThat(publishedStaging).isEqualTo(150L);
    }

    @Test
    void replaceProtectedRowsPaginationKeepsManagedTargetEntitiesBounded() {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "bounds-replace");
        this.stagingRowRepository.saveAndFlush(scopedStagingRow(task.getId(), "BOUND_REPLACE_DEF",
                "REGION", "R1", "STAGED", "{}"));
        List<ConfigDataRow> protectedRows = new ArrayList<>();
        for (int i = 0; i < 450; i++) {
            ConfigDataRow row = new ConfigDataRow();
            row.setDefCode("BOUND_REPLACE_DEF");
            row.setScopeType("REGION");
            row.setScopeKey("R1");
            row.setRowKey("P" + i);
            row.setDataJson("{\"code\":\"P" + i + "\"}");
            protectedRows.add(row);
        }
        this.dataRowRepository.saveAllAndFlush(protectedRows);
        DetachRecorder recorder = recordReleaser();
        TransactionTemplate tx = new TransactionTemplate(this.transactionManager);

        Integer conflicts = tx.execute(status -> this.configDataService.deleteRowsOutOfRange(
                "BOUND_REPLACE_DEF", "REGION", task.getId(), LocalDateTime.now().minusHours(1), row -> {
                }));

        assertThat(conflicts).isEqualTo(450);
        assertThat(detachedSizesOf(recorder, ConfigDataRow.class)).containsExactly(200, 200, 50);
        assertThat(recorder.beforePeak.get()).isPositive().isLessThanOrEqualTo(210);
        assertThat(recorder.afterPeak.get()).isLessThanOrEqualTo(5);
        assertThat(this.dataRowRepository.countByDefCode("BOUND_REPLACE_DEF")).isEqualTo(450);
    }

    private DetachRecorder recordReleaser() {
        DetachRecorder recorder = new DetachRecorder();
        doAnswer(invocation -> {
            recorder.events.add("F");
            return invocation.callRealMethod();
        }).when(this.managedEntityReleaser).flush();
        doAnswer(invocation -> {
            recorder.events.add("D");
            recorder.beforePeak.accumulateAndGet(this.managedEntityProbe.managedTargetCount(), Math::max);
            Collection<?> argument = invocation.getArgument(0);
            recorder.detached.add(argument == null ? List.of() : List.copyOf(argument));
            Object result = invocation.callRealMethod();
            recorder.afterPeak.accumulateAndGet(this.managedEntityProbe.managedTargetCount(), Math::max);
            return result;
        }).when(this.managedEntityReleaser).detachAll(anyCollection());
        doAnswer(invocation -> {
            Object entity = invocation.getArgument(0);
            recorder.events.add("d");
            recorder.singleDetached.add(entity);
            recorder.beforePeak.accumulateAndGet(this.managedEntityProbe.managedTargetCount(), Math::max);
            Object result = invocation.callRealMethod();
            recorder.afterPeak.accumulateAndGet(this.managedEntityProbe.managedTargetCount(), Math::max);
            return result;
        }).when(this.managedEntityReleaser).detach(any());
        return recorder;
    }

    private static List<Integer> detachedSizesOf(DetachRecorder recorder, Class<?> type) {
        return recorder.detached.stream()
                .filter(collection -> !collection.isEmpty())
                .filter(collection -> collection.stream().allMatch(type::isInstance))
                .map(Collection::size)
                .toList();
    }

    private ConfigDefinition globalDef(String code, ConfigField... fields) {
        ConfigDefinition def = new ConfigDefinition();
        def.setCode(code);
        def.setName(code);
        def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        def.setFields(new ArrayList<>(List.of(fields)));
        return def;
    }

    private ConfigField keyField(String code, String label) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(true);
        field.setKey(true);
        return field;
    }

    private ConfigField refField(String code, String label, String refDefCode, String refFieldCode) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.REFERENCE);
        field.setRefDefCode(refDefCode);
        field.setRefFieldCode(refFieldCode);
        return field;
    }

    private Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private Job saveJob(Long taskId, Job.JobType type, Job.JobStatus status) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(status);
        return this.jobRepository.saveAndFlush(job);
    }

    private ConfigStagingRow stagingRow(Long taskId, String defCode, String rowKey, String dataJson) {
        return scopedStagingRow(taskId, defCode, "GLOBAL", null, rowKey, dataJson);
    }

    private ConfigStagingRow scopedStagingRow(Long taskId, String defCode, String scopeType, String scopeKey,
                                              String rowKey, String dataJson) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setTaskId(taskId);
        row.setDefCode(defCode);
        row.setScopeType(scopeType);
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        row.setDataJson(dataJson);
        return row;
    }

    private void upload(Long taskId, ConfigDefinition def, List<Map<String, Object>> rows) throws Exception {
        StoredFile stored = this.fileStorage.allocate(".xlsx");
        this.excelWriter.write(def, rows, stored.pathString());
        TaskFile file = this.taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, def.getCode(), "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(def.getCode());
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(def.getCode() + ".xlsx");
        file.setRowCount(rows.size());
        this.taskFileRepository.saveAndFlush(file);
    }

    @TestConfiguration
    static class ProbeConfig {

        @Bean
        ManagedEntityProbe managedEntityProbe(EntityManagerFactory entityManagerFactory) {
            return new ManagedEntityProbe(entityManagerFactory);
        }
    }

    static final class ManagedEntityProbe {

        private final EntityManagerFactory entityManagerFactory;

        private ManagedEntityProbe(EntityManagerFactory entityManagerFactory) {
            this.entityManagerFactory = entityManagerFactory;
        }

        int managedTargetCount() {
            EntityManager entityManager = EntityManagerFactoryUtils
                    .getTransactionalEntityManager(this.entityManagerFactory);
            if (entityManager == null) {
                throw new IllegalStateException("No transactional EntityManager bound to current thread");
            }
            PersistenceContext context = entityManager.unwrap(SessionImplementor.class).getPersistenceContext();
            int count = 0;
            for (Object entity : context.getEntitiesByKey().values()) {
                if (entity instanceof ConfigDataRow || entity instanceof ConfigStagingRow
                        || entity instanceof PrecheckReferenceValue) {
                    count++;
                }
            }
            return count;
        }
    }

    private static final class DetachRecorder {

        private final List<String> events = new ArrayList<>();
        private final List<List<?>> detached = new ArrayList<>();
        private final List<Object> singleDetached = new ArrayList<>();
        private final AtomicInteger beforePeak = new AtomicInteger();
        private final AtomicInteger afterPeak = new AtomicInteger();
    }
}
