package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 已知信息复用（2026-10-28）：工具描述与系统提示词同批收口 —— 已知配置定义/条件直接调用，
 * {@code generative_form} 只用于配置项选择，不用于无新增/删除/改选意图的已知配置复述或二次确认。
 *
 * <p>工具描述唯一来源是 {@link AiTools} 的 {@code @Tool(description)}；本用例直接锁注解文本，
 * 防关键字句与旧口径回流。
 */
class KnownInfoToolDescriptionsTest {

    private static String annotationDescription(String method, Class<?>... parameterTypes) throws Exception {
        Method target = AiTools.class.getMethod(method, parameterTypes);
        Tool tool = target.getAnnotation(Tool.class);
        assertNotNull(tool, method + " 必须带 @Tool");
        return tool.description();
    }

    @Test
    void workspaceStateDescriptionClarifiesRunSnapshotBindingAndLiveReads() throws Exception {
        String annotation = annotationDescription("getWorkspaceState", Long.class,
                org.springframework.ai.chat.model.ToolContext.class);

        assertTrue(annotation.contains("page/taskId 取自当前 run 绑定快照，不取自实时前端路由"), annotation);
        assertTrue(annotation.contains("按该 taskId 实时读取任务、作业、文件与已保存结果"), annotation);
        assertTrue(annotation.contains("页面未提交选择"), annotation);
        assertFalse(annotation.contains("page/taskId 取自实时前端路由"), annotation);
    }

    @Test
    void generativeFormDescriptionBansKnownInfoConfirmationAndAutoReask() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("配置项选择"), annotation);
        assertTrue(annotation.contains("不用于已知配置复述、二次确认、导出筛选或取消后的自动重问"), annotation);
        assertFalse(annotation.contains("不用于无新增/删除/改选意图的已知配置复述或二次确认"), annotation);
    }

    @Test
    void generativeFormDeclaresPurposeAndSlotRelease() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("固定配置项选择表单"), annotation);
        assertTrue(annotation.contains("宿主选择卡"), annotation);
        assertTrue(annotation.contains("selectedDefs"), annotation);
        assertTrue(annotation.contains("不推进向导"), annotation);
        assertFalse(annotation.contains("启动确认卡"), annotation);
    }

    @Test
    void createTaskDescriptionLeavesConditionDetailsToParameters() throws Exception {
        String annotation = annotationDescription("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, org.springframework.ai.chat.model.ToolContext.class);

        assertTrue(annotation.contains("创建 NEW 任务，或按用户明确要求续接当前导出任务。"), annotation);
        assertTrue(annotation.contains("创建只产生任务，不启动作业；配置或筛选尚未确定时不要追问。"), annotation);
        assertTrue(annotation.contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。"), annotation);
        assertFalse(annotation.contains("先按用户语义选择字段，再规范化值"), annotation);
        assertFalse(annotation.contains("fieldCode"), annotation);
        assertFalse(annotation.contains("taxCalcCommunityCode"), annotation);
    }

    @Test
    void listConfigDefsDescriptionDropsLegacyLevelNarrowing() throws Exception {
        String annotation = annotationDescription("listConfigDefs");
        assertFalse(annotation.contains("level 可收窄"), annotation);
        assertTrue(annotation.contains("本工具无 level/levels 入参。"), annotation);
        assertTrue(annotation.contains("读取配置定义目录，仅用于创建或续接任务前的配置名称、简称、别名、定义层级选择或模糊描述的一次定向目录校准，以及用户明确要求浏览配置目录或询问配置业务用途的场景"), annotation);
        assertTrue(annotation.contains("不得用于回答字段类型、必填、主键、引用、枚举值、字段结构或技术 schema，用户询问这些内容时不要调用本工具，不得编造字段信息，应按业务知识库可用信息回答，未知时说明无法提供或引导用户在配置定义管理侧查看"), annotation);
        assertFalse(annotation.contains("用于配置定义问答"), annotation);
        assertTrue(annotation.contains("配置泛称或无具体配置引用时不调用本工具"), annotation);
        assertFalse(annotation.contains("创建前的配置校准"), annotation);
        assertFalse(annotation.contains("配置泛称后接单个编码"), annotation);
        assertFalse(annotation.contains("有这些引用时必须先且仅调用一次本工具"), annotation);
        assertFalse(annotation.contains("完全没有配置引用，或只有数据编码列表和单独“配置”泛称时不用目录摸底"), annotation);
        assertTrue(annotation.contains("先分离数据编码与配置引用。用户明确按名称包含、关键词或相关语义筛选配置时，从目录中选择所有符合的配置并去重"), annotation);
        assertTrue(annotation.contains("点名单个配置时，结合目录登记的全称、简称、别名和描述理解用户意图并按目录现有项校准"), annotation);
        assertTrue(annotation.contains("目录名称去掉末尾通用类型后缀“配置”后的完整业务术语也是通用简称"), annotation);
        assertTrue(annotation.contains("可对名称做 Unicode NFKC、英文统一小写、常见连字符及下划线与空白差异归一"), annotation);
        assertTrue(annotation.contains("错字、重复、拼音、谐音或部分名等常见表达可结合目录语义理解，但不得编造目录外配置"), annotation);
        assertTrue(annotation.contains("NEW 中确实无法识别时交创建后的选择卡，不反复查询、不追加 KB/目录调用"), annotation);
        assertFalse(annotation.contains("get_config_def"), annotation);
        assertFalse(annotation.contains("具体引用按以下顺序校准"), annotation);
        assertFalse(annotation.contains("匹配以目录登记的全称、简称、别名和描述为依据"), annotation);
        assertFalse(annotation.contains("错字、重复或截断等异常原文直接视为无法唯一确定"), annotation);
        assertFalse(annotation.contains("仅凭名称前缀、子串相似或相关概念不算唯一"), annotation);
        assertFalse(annotation.contains("折叠连续空白并去除首尾空白"), annotation);
        assertFalse(annotation.contains("只有裸数据编码或不指向具体定义的泛称"), annotation);
        assertFalse(annotation.contains("保留正常语义理解"), annotation);
        assertFalse(annotation.contains("不属于名称截断"), annotation);
        assertFalse(annotation.contains("均不能形成唯一命中"), annotation);
        assertFalse(annotation.contains("只有唯一确定时才采用权威编码"), annotation);
    }
}
