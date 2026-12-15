package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.extension.ExtendWith;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T3-3 用例：<b>导出作业失败必须落 {@code validation_issues}</b>（项级 + 作业级）。
 *
 * <p>缺口背景（M2-T3 设计卡 §T3-3 原文）：{@link ExportJobRunner} 的两个 catch 此前只
 * {@code log.error} + 计数，失败原因对 REST 通道不可见 —— {@code GET /api/jobs/{id}/issues}
 * 返回空、前端明细区无可展示条目。本用例锁住三件事：
 * <ol>
 * <li><b>项级失败落 issue</b>：severity=ERROR、defCode=失败配置项、rowKey/fieldCode 留空、
 * message 为现行通用失败文案（异常详情仅保留在日志）且不超过列宽 1024；
 * <li><b>幂等</b>：同一 jobId 的历史 issue 在开工时被 {@code deleteByJobId} 清掉，不叠加；
 * <li><b>端点可见</b>：{@code JobService#findIssues}（issues 端点的服务层）能读到该条目。
 * </ol>
 *
 * <p>作业级 issue（{@code defCode="-"}）的用例在
 * {@link ExportJobRunnerJobLevelIssueTest}（外层 catch 需要可注入的假件，故用纯 Mockito 形态）。
 */
@ExtendWith(TenantContextExtension.class)
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:t3b-export-issues;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/t3b-export-issues-files"
})
class ExportJobRunnerIssuesTest {

    private static final String SYS_PARAM = "SYS_PARAM";

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private JobService jobService;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private ValidationIssueRepository issueRepository;
    @Autowired
    private ExportJobInputStore inputStore;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ConfigDefinitionRepository definitionRepository;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    private ObjectMapper objectMapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    /** 该作业下的 issue（走 issues 端点的服务层同一条读路径）。 */
    private List<ValidationIssue> issuesOf(Long jobId) {
        return jobService.findIssues(jobId, 0, 50).getContent();
    }

    // ── ① 项级失败 → validation_issues 可见 ERROR 条目 ──

    @Test
    void itemLevelFailureWritesErrorIssueWithinColumnWidth() {
        ensureDefinitions();
        // 非法操作符（超长形态）：ConditionEvaluator.validate 抛 IllegalArgumentException，
        // 且异常消息长度远超列宽 1024 —— 同时覆盖"列宽保护"这条隐性坑
        String bogusOperator = "X".repeat(1200);
        String condition = conditionText("paramKey", bogusOperator);
        long taskId = exportTaskWithCondition("T3B-导出-项级失败", condition);
        Job job = runExport(taskId, condition);

        assertThat(job.getStatus()).as("项级失败 → 作业 FAILED").isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).as("ErrorCount 计入本次项级失败").isGreaterThanOrEqualTo(1);

        List<ValidationIssue> issues = issuesOf(job.getId());
        assertThat(issues).as("该作业下恰 1 条 issue（本轮的项级失败）").hasSize(1);

        ValidationIssue issue = issues.get(0);
        assertThat(issue.getSeverity()).isEqualTo(ValidationIssue.Severity.ERROR);
        assertThat(issue.getDefCode()).isEqualTo(SYS_PARAM);
        assertThat(issue.getRowKey()).as("导出失败不是行级问题，rowKey 留空").isNull();
        assertThat(issue.getFieldCode()).as("导出失败不是字段级问题，fieldCode 留空").isNull();
        assertThat(issue.getMessage()).isEqualTo("导出失败，请查看服务日志或稍后重试");
        assertThat(issue.getMessage().length())
                .as("message 必须落在列宽 1024 内（超长异常消息不得让 INSERT 失败）")
                .isLessThanOrEqualTo(1024);

        // ② 端点级可见（issues 端点的服务层就是 JobService#findIssues）
        Page<ValidationIssue> page = jobService.findIssues(job.getId(), 0, 50);
        assertThat(page.getContent()).extracting(ValidationIssue::getDefCode).containsExactly(SYS_PARAM);
    }

    // ── ③ 幂等：历史 issue 不叠加 ──

    @Test
    void rerunClearsPreviousIssuesForTheSameJob() {
        ensureDefinitions();
        // 预置 2 条"历史 issue"（同一 jobId 上的旧记录）——必须在本次 run 之前写好：
        // 生产侧同一作业行不可重跑（job_items 上有 (job_id, def_code) 唯一约束），
        // 故"重跑"的语义只能由"开工时的 deleteByJobId 幂等清理"表达
        Task task = taskService.create(Task.TaskType.EXPORT, "T3B-导出-幂等");
        taskService.selectDefs(task.getId(), List.of(SYS_PARAM));
        String condition = conditionText("paramKey", "BOGUS_OP");

        Job job = new Job();
        job.setTaskId(task.getId());
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        seedIssue(job.getId(), "LEGACY-A");
        seedIssue(job.getId(), "LEGACY-B");
        assertThat(issuesOf(job.getId())).as("预置的历史 issue 已落库").hasSize(2);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            exportJobRunner.run(freezeInput(jobRepository.findById(job.getId()).orElseThrow(), condition));
        }
        assertThat(issuesOf(job.getId()))
                .as("开工时 deleteByJobId 清掉历史，最终只剩本轮的 issue（计数不叠加）")
                .hasSize(1)
                .allSatisfy(issue -> assertThat(issue.getDefCode()).isEqualTo(SYS_PARAM));
    }

    // ── 成功路径回归：不产 issue（不误伤） ──

    @Test
    void successfulExportWritesNoIssue() {
        ensureDefinitions();
        Task task = taskService.create(Task.TaskType.EXPORT, "T3B-导出-成功无 issue");
        taskService.selectDefs(task.getId(), List.of("ROLE_DICT"));

        Job job = runExport(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(issuesOf(job.getId())).isEmpty();
    }

    // ───────────────────────── helpers ─────────────────────────

    /**
     * 测试自有定义与数据（不依赖已删除的 glm 种子）：SYS_PARAM 用于项级失败，
     * ROLE_DICT 用于成功路径（1 行数据）。
     */
    private void ensureDefinitions() {
        ensureDefinition(SYS_PARAM, "系统参数", "paramKey", "参数键");
        ensureDefinition("ROLE_DICT", "角色字典", "roleCode", "角色编码");
        if (this.dataRowRepository.countByDefCode("ROLE_DICT") == 0) {
            ConfigDataRow row = new ConfigDataRow();
            row.setDefCode("ROLE_DICT");
            row.setScopeType("GLOBAL");
            row.setRowKey("ADMIN");
            row.setDataJson("{\"roleCode\":\"ADMIN\"}");
            this.dataRowRepository.save(row);
        }
    }

    private void ensureDefinition(String code, String name, String fieldCode, String label) {
        if (this.definitionRepository.existsByCode(code)) {
            return;
        }
        ConfigField field = new ConfigField();
        field.setCode(fieldCode);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setKey(true);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(name);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setFields(List.of(field));
        this.definitionService.save(definition);
    }

    private long exportTaskWithCondition(String title, String conditionText) {
        Task task = taskService.create(Task.TaskType.EXPORT, title);
        taskService.selectDefs(task.getId(), List.of(SYS_PARAM));
        return task.getId();
    }

    private Job runExport(Long taskId) {
        return runExport(taskId, null);
    }

    private Job runExport(Long taskId, String conditionText) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            exportJobRunner.run(freezeInput(job, conditionText));
        }
        return jobRepository.findById(job.getId()).orElseThrow();
    }

    private Job freezeInput(Job job, String conditionText) {
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> conditions = conditionText == null ? java.util.Map.of()
                    : this.objectMapper.readValue(conditionText, java.util.Map.class);
            Task task = this.taskService.findById(job.getTaskId());
            java.util.List<ExportJobInput.Item> items = task.getItems().stream()
                    .map(item -> new ExportJobInput.Item(item.getDefCode(),
                            SYS_PARAM.equals(item.getDefCode()) ? conditions : java.util.Map.of()))
                    .toList();
            this.inputStore.freeze(1L, 101L, job.getId(), job.getTaskId(),
                    new ExportFilterDraftStore.Draft(items, 1L));
            return job;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void seedIssue(Long jobId, String defCode) {
        ValidationIssue legacy = new ValidationIssue();
        legacy.setJobId(jobId);
        legacy.setDefCode(defCode);
        legacy.setSeverity(ValidationIssue.Severity.ERROR);
        legacy.setMessage("历史遗留 issue");
        issueRepository.save(legacy);
    }

    private String conditionText(String fieldCode, String operator) {
        return "{\"fields\":[{\"fieldCode\":\"" + fieldCode + "\",\"operator\":\"" + operator
                + "\",\"value\":\"x\"}]}";
    }
}
