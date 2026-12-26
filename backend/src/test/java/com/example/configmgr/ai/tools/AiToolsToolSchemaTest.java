package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiToolsToolSchemaTest {

    @Test
    void legacySetConditionsToolIsNotRegistered() {
        List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
                .toolObjects(new AiTools(null, null, null))
                .build()
                .getToolCallbacks());
        List<String> names = new ArrayList<>();
        for (ToolCallback callback : callbacks) {
            names.add(callback.getToolDefinition().name());
        }

        assertThat(names).doesNotContain("set_condition", "set_conditions");
    }

    @Test
    void checkJobStatusSchemaExposesOnlyJobIdAndKeepsToolContextHidden() throws Exception {
        ToolCallback checkJobStatus = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.CHECK_JOB_STATUS.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(checkJobStatus.getToolDefinition().inputSchema());
        List<String> propertyNames = new ArrayList<>();
        document.path("properties").fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).containsExactly("jobId");
        assertThat(checkJobStatus.getToolDefinition().description())
                .contains("状态", "进度", "错误数", "不得把任务 ID 当 jobId");
    }

    @Test
    void startReviewSchemaAcceptsNoCandidateParameterAndDeclaresPrecheckGate() throws Exception {
        ToolCallback startReview = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.START_REVIEW.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(startReview.getToolDefinition().inputSchema());
        List<String> propertyNames = new ArrayList<>();
        document.path("properties").fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).isEmpty();
        assertThat(startReview.getToolDefinition().description())
                .contains("提交复核", "最新预检", "不指定或编造复核人");
    }

    @Test
    void downloadTaskIdSchemaAnchorsCurrentWorkspaceTaskAndRequiresNavigationForOtherTasks() throws Exception {
        ToolCallback download = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.DOWNLOAD_EXPORT_FILES.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(download.getToolDefinition().inputSchema());
        List<String> propertyNames = new ArrayList<>();
        document.path("properties").fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).containsExactlyInAnyOrder("taskId", "defCodes");
        JsonNode taskId = document.path("properties").path("taskId");
        assertThat(taskId.path("type").asText()).isEqualTo("string");
        assertThat(taskId.path("description").asText())
                .isEqualTo("任务 ID 十进制字符串。调用前核对当前 <workspace_state> 中的任务号（context.taskId）：用户说“这个/当前/本任务”时，taskId 必须等于该任务号，即使历史消息、工具结果或任务列表中出现了更新的任务号也不得改用或优先选用历史较新任务。用户明确指定其他 EXPORT 任务号时，必须先调用 navigate_to(page=\"export\", taskId=目标任务)，导航成功并刷新当前工作区后再调用本工具下载。");
        assertThat(download.getToolDefinition().description())
                .contains("仅在用户明确要求下载当前 EXPORT 任务已有导出文件时使用")
                .contains("下载对象以当前 <workspace_state> 中的任务号（context.taskId）为准；用户说“这个/当前/本任务”时不得改用历史消息、工具结果或任务列表中较新的任务号。")
                .contains("用户明确指定其他 EXPORT 任务时，先调用 navigate_to(page=\"export\", taskId=目标任务) 打开并刷新当前工作区后再调用本工具。")
                .contains("浏览器只确认是否发起");
    }

    @Test
    void createTaskDescriptionsDeclareRecognizedConditionSummaryAndKeepSchemaShape() throws Exception {
        ToolCallback createTask = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.CREATE_TASK.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        assertThat(createTask.getToolDefinition().description())
                .contains("准确配置编码（含 Unicode NFKC 与大小写变体）可直接调用本工具，工具按目录权威编码归一；其他明确或疑似配置引用必须先且仅调用一次 list_config_defs，校准后只使用目录权威编码。")
                .contains("匹配出的配置必须全部包含并去重，NEW 确实无法识别时才省略 defCodes 交选择卡，完全没有配置引用时可省略且不摸底。")
                .contains("EXPORT 中原始数据编码与配置名称同现时分别写入 conditions 和 defCodes，不得把限定词拼入 defCodes；EXPORT 中多配置公共计税单元合并为一个公共条件并取值并集。")
                .contains("NEW EXPORT 确实无筛选时省略 conditions 或传 {}，交后续筛选卡。")
                .contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。")
                .doesNotContain("唯一确定后使用目录权威编码",
                        "NEW 无法唯一确定时才省略 defCodes 交选择卡");

        Method createTaskMethod = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
        ToolParam defCodes = createTaskMethod.getParameters()[1].getAnnotation(ToolParam.class);
        assertThat(defCodes.description())
                .contains("配置定义编码数组，每个配置一个元素，去重保序，只放目录权威编码。")
                .contains("NEW 已知准确编码时传完整编码数组；其他配置引用先且仅调用一次 list_config_defs。")
                .contains("匹配出的点名配置必须全部包含且不得无故遗漏")
                .contains("NEW 确实无法识别时才省略、传 null 或 [] 交选择卡，完全没有配置引用时也可省略、传 null 或 []，不先用目录摸底")
                .contains("数据编码和限定词不得写入本字段，公共计税单元条件写入 conditions")
                .doesNotContain("完全未指定具体配置时也可省略、传 null 或 []，不先用目录摸底",
                        "不合并多个配置",
                        "唯一匹配的点名配置必须包含且不得无故为空",
                        "NEW 无法唯一确定时");
        ToolParam conditions = createTaskMethod.getParameters()[2].getAnnotation(ToolParam.class);
        assertThat(conditions.description())
                .contains("用户已给出公共条件时不得按无筛选省略")
                .contains("公共计税单元在单配置和多配置下都不写 defCode，只作用于 TAX_UNIT")
                .contains("多配置分别给出不同值时也合并为一个公共条件，value 取并集去重保序，非法值由预检过滤并保留审计")
                .contains("其他多配置专属字段必须带目标 defCode，同配置同字段不得重复")
                .contains("value 为逐项保留的原始输入字符串数组（编码或完整别名）")
                .contains("公共计税单元条件的 fieldCode 可省略或传 null，由宿主按公共计税单元解析")
                .contains("结果中的 conditionSummary 直接描述实际识别的有效条件")
                .contains("部分有效时追加未采用提示，全部无效时明确说明未识别到有效条件")
                .doesNotContain("先按用户意图确定条件归属",
                        "同一组值明确共享给所选 TAX_UNIT 配置时不写 defCode",
                        "单配置公共计税单元条件不写 defCode，其他单配置条件可省略 defCode",
                        "多配置中逐配置指定值时，即使 fieldCode=taxCalcCommunityCode，也必须分别写对应 defCode");

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(createTask.getToolDefinition().inputSchema());
        JsonNode properties = document.path("properties");
        List<String> propertyNames = new ArrayList<>();
        properties.fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).containsExactlyInAnyOrder("title", "defCodes", "conditions", "clearDefinitions",
                "continuationOfTaskId", "openWizard", "taskType");
        assertThat(properties.path("conditions").path("type").asText()).isEqualTo("object");
        assertThat(properties.path("defCodes").path("type").asText()).isEqualTo("array");
        assertThat(document.at("/properties/conditions/properties/fields").isObject()).isTrue();
        assertThat(createTask.getToolDefinition().inputSchema())
                .contains("原始输入必须交预检，不编造、不预删")
                .contains("明确列表句法按常见中英文列表分隔符及其全角形式拆分")
                .contains("创建阶段目录别名可由预检归一为权威编码");
        assertThat(document.toString()).doesNotContain("\"levels\"", "\"level\"");
        assertThat(java.util.Arrays.stream(AiTools.CreateTaskFieldQueryCondition.class.getRecordComponents())
                .map(component -> component.getName())).containsExactly("fields");
        assertThat(java.util.Arrays.stream(AiTools.FieldCondition.class.getRecordComponents())
                .map(component -> component.getName())).containsExactly("defCode", "fieldCode", "operator", "value");
    }

}
