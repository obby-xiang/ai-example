package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.tools.AiTools.CreateTaskFieldQueryCondition;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 受控的"创建任务"工具替身（活跃确认门工具，通用确认/执行/恢复用例用）。
 *
 * <p>
 * 为什么用它而不是 {@code start_export}：确认门对 {@code start_export} 的批准会先做导出筛选草稿确认
 * （{@code ConfirmGate#prepareExportConfirmation}，需要完整 {@code taskId/revision/items/fingerprint} 入参
 * 与草稿存储）；通用确认/执行/恢复夹具只关心"确认门放行 → 执行一次 → 帧序/台账/租约"，
 * 用同样走确认门的活跃工具 {@code create_task} 避免耦合导出草稿协议。
 *
 * <p>
 * 返回文本刻意带任务号，供"回填给模型的正是工具输出"的断言使用。
 */
public class FakeCreateTaskTool {

    /** 被调用次数（0 = 从未执行，用来断言"拒绝/超时/越 scope 时绝不执行"）。 */
    public final AtomicInteger invocations = new AtomicInteger();

    /** 非空时工具体抛出该异常（模拟工具执行失败出口）。 */
    public volatile RuntimeException failure;

    @Tool(name = "create_task", description = "受控替身：创建导出任务（不会真的写库）")
    public String createTask(
            @ToolParam(description = "任务标题，不传则按导出任务生成默认标题", required = false) String title,
            @ToolParam(description = "NEW 必传的配置定义编码数组（本替身不校验）", required = false) String[] defCodes,
            @ToolParam(description = "NEW 必传条件对象（本替身不校验）", required = false) CreateTaskFieldQueryCondition conditions,
            @ToolParam(description = "续接时明确清空全部配置", required = false) Boolean clearDefinitions,
            @ToolParam(description = "续接当前导出任务时的当前任务号", required = false) Long continuationOfTaskId,
            @ToolParam(description = "是否打开向导；省略或 true 表示打开", required = false) Boolean openWizard,
            ToolContext toolContext) {
        this.invocations.incrementAndGet();
        if (this.failure != null) {
            throw this.failure;
        }
        return "任务已创建（任务 #4242），尚未启动任何作业";
    }

    /** 纯读替身：确认门用例里用于验证"读工具直接执行"（AR-03 后 create_task 不再属于该面）。 */
    @Tool(name = "list_tasks", description = "受控替身：列出任务（纯读，直接执行）")
    public String listTasks() {
        return "没有进行中的任务";
    }

}
