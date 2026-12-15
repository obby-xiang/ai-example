package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.extension.ExtendWith;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.JobItem;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.support.ConfigSeedFixtures;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * I-4 端到端回归：导出成功路径先写条目 COMPLETED，随后写盘失败。
 *
 * <p>旧行为（ITEM_OPEN 门禁直接挡 catch 的 FAILED 补偿）会留下
 * “作业 FAILED、job_item COMPLETED、无导出行”的自相矛盾；本用例在真实 H2 上驱动
 * {@link ExportJobRunner} 并让 {@link ExcelWriter} 抛 IO 异常，证明：
 * 条目被补偿降级为 FAILED、任务项 FAILED、且没有任何 EXPORT 产物行落库。
 */
@ExtendWith(TenantContextExtension.class)
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:i4-export-failure;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/i4-export-failure-files"
})
class ExportFailureCompensationTest {

    private static final String SYS_PARAM = "SYS_PARAM";

    @MockitoBean
    private ExcelWriter excelWriter;

    @MockitoBean
    private ExportJobInputStore inputStore;

    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ConfigDefinitionRepository definitionRepository;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;

    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private JobItemRepository jobItemRepository;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;

    /** 产品已不内置 SYS_PARAM 种子：本类需要真实定义才能进入逐条目处理（测试自有，幂等）。 */
    @BeforeEach
    void seedSysParamDefinition() {
        ConfigSeedFixtures.ensureDefinition(this.definitionService, this.definitionRepository,
                ConfigSeedFixtures.definition(SYS_PARAM, "系统参数",
                        ConfigSeedFixtures.string("paramKey", "参数键", true, true),
                        ConfigSeedFixtures.string("paramValue", "参数值", true, false),
                        ConfigSeedFixtures.string("paramType", "参数类型", false, false),
                        ConfigSeedFixtures.bool("editable", "可编辑", false, false)));
        // 断言要求条目 processed/total > 0：补一条测试自有数据行（不恢复生产种子/DataSeedRunner）。
        ConfigSeedFixtures.ensureRows(this.dataRowRepository, List.of(ConfigSeedFixtures.row(SYS_PARAM,
                "GLOBAL", null, "P1",
                ConfigSeedFixtures.data("paramKey", "k", "paramValue", "v", "paramType", "t", "editable", true))));
    }

    @Test
    void failedExcelWriteDowngradesCompletedItemAndLeavesNoArtifact() throws Exception {
        Task task = taskService.create(Task.TaskType.EXPORT, "I4-导出写盘失败");
        taskService.selectDefs(task.getId(), List.of(SYS_PARAM));

        doThrow(new IOException("disk full in test"))
                .when(this.excelWriter).write(any(), anyList(), anyString());

        Job job = new Job();
        job.setTaskId(task.getId());
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        // 生产由 createAndStartExport 先冻结输入；本用例直接驱动 runner，按同一形状补测试自有冻结输入。
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(new ExportJobInput(task.getId(),
                List.of(new ExportJobInput.Item(SYS_PARAM, Map.of())), 1L, "i4-export-failure-fingerprint"));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            exportJobRunner.run(job);
        }

        Job storedJob = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(storedJob.getStatus()).as("写盘失败 → 作业 FAILED")
                .isEqualTo(Job.JobStatus.FAILED);
        assertThat(storedJob.getErrorCount()).isPositive();

        JobItem item = jobItemRepository.findByJobIdAndDefCode(job.getId(), SYS_PARAM).orElseThrow();
        assertThat(item.getStatus())
                .as("成功路径先写 COMPLETED，catch 必须补偿降级为 FAILED")
                .isEqualTo("FAILED");
        assertThat(item.getProcessed()).isPositive();
        assertThat(item.getTotal()).isPositive();

        TaskItem taskItem = taskItemRepository.findByTaskIdAndDefCode(task.getId(), SYS_PARAM).orElseThrow();
        assertThat(taskItem.getStatus()).isEqualTo("FAILED");

        assertThat(taskFileRepository.findByTaskIdAndDefCodeAndFileType(task.getId(), SYS_PARAM, "EXPORT"))
                .as("写盘失败不得留下 EXPORT 产物行（状态与产物一致）").isEmpty();
    }
}
