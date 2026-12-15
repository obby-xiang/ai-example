package com.example.configmgr.data.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.ExportJobRunner;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.support.ConfigSeedFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 收尾守卫③（S5.a §5 待裁决 #3 / S5.b 裁决"采纳，优先级最高"）的回归用例：
 * <b>未知操作符抛 {@link IllegalArgumentException}</b>（原为 {@code default → true} 静默放行）。
 *
 * <p>为什么这是守卫而不是风格问题：静默放行 = 忽略该条件 = <b>导出范围比用户预期更宽</b>
 * （用户以为筛掉了，实际全量导出/发布）——数据面后果。
 *
 * <p>两条出口都断言：
 * <ul>
 * <li>列表/计数端点：{@code parseCondition} 在逐行求值前校验 → 400（行数为 0 时同样 400）；</li>
 * <li>导出作业：早失败 → 该配置项与作业 FAILED，且不产出导出文件（绝不产出"更宽"的件）。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s5f-condition-operator;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/s5f-test-files"
})
class ConditionOperatorGuardTest {

    private static final String DEF = "SYS_PARAM";

    /** 用例自备的已发布行；只清理这一条，不碰生产种子/其它行。 */
    private static final String SYS_PARAM_ROW_KEY = "S5F-GUARD-ROW";

    /** 前端 {@code types/condition.ts#ConditionOperator} 与后端求值器的公共算子集。 */
    private static final List<String> REGISTERED = List.of(
            "EQ", "NE", "CONTAINS", "LIKE", "STARTS_WITH", "IN", "EMPTY", "NOT_EMPTY", "GT", "GTE", "LT", "LTE");

    private static final Map<String, ConfigField.FieldType> TYPES = Map.of("code", ConfigField.FieldType.STRING);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private TaskService taskService;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private ExportJobInputStore inputStore;
    @Autowired
    private ConfigDataService configDataService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ConfigDefinitionRepository definitionRepository;

    private boolean createdSysParamDefinition;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void seedSysParamRow() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.createdSysParamDefinition = !this.definitionRepository.existsByCode(DEF);
        ConfigSeedFixtures.ensureDefinition(this.definitionService, this.definitionRepository,
                ConfigSeedFixtures.definition(DEF, "系统参数",
                        ConfigSeedFixtures.string("paramKey", "参数键", true, true),
                        ConfigSeedFixtures.string("paramValue", "参数值", true, false),
                        ConfigSeedFixtures.string("paramType", "参数类型", false, false),
                        ConfigSeedFixtures.bool("editable", "可编辑", false, false)));
        ConfigDataRow row = this.dataRowRepository.findRow(DEF, "GLOBAL", null, SYS_PARAM_ROW_KEY)
                .orElseGet(ConfigDataRow::new);
        row.setDefCode(DEF);
        row.setScopeType("GLOBAL");
        row.setScopeKey(null);
        row.setRowKey(SYS_PARAM_ROW_KEY);
        row.setDataJson("{\"paramKey\":\"" + SYS_PARAM_ROW_KEY + "\",\"paramValue\":\"guard\"}");
        this.dataRowRepository.save(row);
    }

    @AfterEach
    void removeSysParamRow() {
        this.identity.close();
        this.dataRowRepository.findRow(DEF, "GLOBAL", null, SYS_PARAM_ROW_KEY)
                .ifPresent(this.dataRowRepository::delete);
        if (this.createdSysParamDefinition) {
            this.definitionRepository.findByCode(DEF).ifPresent(this.definitionRepository::delete);
        }
    }

    // ── 求值器单元面 ──

    @Test
    void evaluatorThrowsOnUnknownOperator() {
        assertThatThrownBy(() -> ConditionEvaluator.matches(Map.of("code", "CNY"), cond("BETWEEN", "CNY"), TYPES))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("BETWEEN");
    }

    @Test
    void evaluatorAcceptsEveryRegisteredOperator() {
        for (String op : REGISTERED) {
            Object value = "IN".equals(op) ? List.of("CNY") : "CNY";
            assertThatCode(() -> ConditionEvaluator.matches(Map.of("code", "CNY"), cond(op, value), TYPES))
                    .as("已登记算子 %s 不得被守卫误伤", op)
                    .doesNotThrowAnyException();
            assertThatCode(() -> ConditionEvaluator.validate(cond(op, value))).doesNotThrowAnyException();
        }
    }

    @Test
    void validateRejectsUnknownOperatorIndependentOfRowData() {
        assertThatThrownBy(() -> ConditionEvaluator.validate(cond("BETWEEN", "1")))
                .isInstanceOf(CodedIllegalArgumentException.class)
                .hasMessageContaining("BETWEEN")
                .extracting(ex -> ((CodedIllegalArgumentException) ex).getCode())
                .isEqualTo(ErrorCodes.CONDITION_OPERATOR_UNKNOWN);
    }

    // ── REST 通道：列表 / 计数端点 → 400 ──

    @Test
    void listEndpointReturns400OnUnknownOperator() throws Exception {
        mockMvc.perform(get("/api/data/{def}", DEF).param("conditions", betweenJson()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(ErrorCodes.CONDITION_OPERATOR_UNKNOWN))
                .andExpect(jsonPath("$.message").value("未知的查询条件操作符"))
                .andExpect(jsonPath("$.message").value(not(containsString("BETWEEN"))))
                .andExpect(jsonPath("$.message").value(not(containsString("paramKey"))));
    }

    @Test
    void unknownOperatorIsRejectedEvenWhenNoRowMatches() throws Exception {
        // 极端边界：一个 rowKey 根本不存在的定义也要 400（不能因"恰好没行"而静默通过）
        mockMvc.perform(get("/api/data/{def}", "NO_SUCH_DEF_FOR_GUARD").param("conditions", betweenJson()))
                .andExpect(status().isBadRequest());
    }

    // ── 作业通道：导出作业 FAILED，且不产出导出文件（不静默放宽）──

    @Test
    void exportJobFailsInsteadOfWideningScope() throws Exception {
        long rowsBefore = dataRowRepository.countByDefCode(DEF);
        assertThat(rowsBefore).as("前置：SYS_PARAM 有已发布行").isGreaterThan(0);

        Task task = taskService.create(Task.TaskType.EXPORT, "S5F-守卫③-未知操作符");
        long taskId = task.getId();
        taskService.selectDefs(taskId, List.of(DEF));

        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        ExportJobInput.Item item = new ExportJobInput.Item(DEF, Map.of("fields", List.of(
                Map.of("fieldCode", "paramKey", "operator", "BETWEEN", "value", "a"))));
        this.inputStore.freeze(1L, 101L, job.getId(), taskId,
                new ExportFilterDraftStore.Draft(List.of(item), 1L));
        try {
            this.configDataService.parseCondition(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(item.conditions()));
            throw new AssertionError("未到达未知算子校验");
        } catch (CodedIllegalArgumentException ex) {
            assertThat(ex.getCode()).isEqualTo(ErrorCodes.CONDITION_OPERATOR_UNKNOWN);
            System.out.println("CONDITION_OPERATOR_UNKNOWN operator=BETWEEN code=" + ex.getCode());
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            exportJobRunner.run(job);
        }

        Job finished = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).as("未知操作符 → 作业 FAILED（不得产出一份更宽的文件）")
                .isEqualTo(Job.JobStatus.FAILED);
        assertThat(finished.getErrorCount()).isEqualTo(1);
        assertThat(taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, DEF, "EXPORT"))
                .as("不得落导出文件").isEmpty();
        assertThat(taskItemRepository.findByTaskIdAndDefCode(taskId, DEF).orElseThrow().getStatus())
                .as("未知操作符 → 任务项 FAILED")
                .isEqualTo("FAILED");
    }

    // ───────────────────────── helpers ─────────────────────────

    /** 未知操作符（BETWEEN 只存在于前端表单草案层，传输口径里不应出现）。 */
    private String betweenJson() {
        return "{\"fields\":[{\"fieldCode\":\"paramKey\",\"operator\":\"BETWEEN\",\"value\":\"a\"}]}";
    }

    private QueryCondition cond(String operator, Object value) {
        QueryCondition.FieldCondition fc = new QueryCondition.FieldCondition();
        fc.setFieldCode("code");
        fc.setOperator(operator);
        fc.setValue(value);
        QueryCondition c = new QueryCondition();
        c.setFields(new ArrayList<>(List.of(fc)));
        return c;
    }
}
