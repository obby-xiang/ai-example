package com.example.configmgr.ai.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 当前原始用户消息中可确定的新建任务意图；冲突或未知保持歧义。
 */
public record CreateTaskIntent(boolean isCreationRequested, String taskType) {

    public static final String EXTRA_KEY = "createTaskIntent";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern EXPORT = Pattern.compile("\\bexport\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMPORT = Pattern.compile("\\bimport\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREATE = Pattern.compile("\\bcreate\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATED_ACTION = Pattern.compile(
            "(?:不要|请勿|别|无需|不必|禁止|不)\\s*(?:创建|新建|另建|导出|导入)"
                    + "|\\b(?:do not|don't|dont|never|no need to|please do not|please don't)\\s+(?:create|export|import)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_CREATION_ACTION = Pattern.compile(
            "\\b(?:list|show|query|status|what|which|why|is|are|how|whether|can|could|should|download|open|view|browse)\\b",
            Pattern.CASE_INSENSITIVE);

    public static CreateTaskIntent resolve(String userText) {
        return resolve(userText, null);
    }

    public static CreateTaskIntent resolve(String userText, AiContext context) {
        if (StringUtils.isBlank(userText)) {
            return new CreateTaskIntent(false, null);
        }
        boolean export = userText.contains("导出") || EXPORT.matcher(userText).find();
        boolean importTask = userText.contains("导入") || IMPORT.matcher(userText).find();
        boolean explicitCreate = userText.contains("创建") || userText.contains("新建") || userText.contains("另建")
                || CREATE.matcher(userText).find();
        boolean nonCreationAction = userText.contains("查询") || userText.contains("查看") || userText.contains("下载")
                || userText.contains("打开") || userText.contains("浏览") || userText.contains("列出")
                || userText.contains("列表") || userText.contains("有哪些") || userText.contains("有什么")
                || userText.contains("多少") || userText.contains("状态") || userText.contains("什么")
                || userText.contains("如何") || userText.contains("怎么") || userText.contains("怎样")
                || userText.contains("为什么") || userText.contains("是否") || userText.contains("能否")
                || userText.contains("吗") || userText.contains("?") || userText.contains("？")
                || NON_CREATION_ACTION.matcher(userText).find();
        boolean reusableTask = isReusableTask(context);
        boolean creation = !NEGATED_ACTION.matcher(userText).find() && !nonCreationAction
                && (explicitCreate || !reusableTask && (export || importTask));
        String type = export == importTask ? null : export ? "EXPORT" : "IMPORT";
        return new CreateTaskIntent(creation, type);
    }

    private static boolean isReusableTask(AiContext context) {
        return context != null && context.getTaskId() != null && !isTerminalTask(context);
    }

    private static boolean isTerminalTask(AiContext context) {
        return context != null && context.getTaskId() != null
                && StringUtils.equalsAnyIgnoreCase(context.getTaskStatus(), "COMPLETED", "CANCELLED");
    }

    public static AiContext enrich(AiContext context, String userText) {
        AiContext source = context == null ? AiContext.empty() : context;
        Map<String, Object> extra = source.getExtra() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source.getExtra());
        extra.put(EXTRA_KEY, resolve(userText, source).toMap());
        return AiContext.of(source.getPage(), source.getTaskType(), source.getStep(), source.getTaskId(),
                source.getTaskStatus(), extra);
    }

    public static CreateTaskIntent fromContext(AiContext context) {
        if (context == null || context.getExtra() == null
                || !(context.getExtra().get(EXTRA_KEY) instanceof Map<?, ?> values)) {
            return new CreateTaskIntent(false, null);
        }
        boolean creation = Boolean.TRUE.equals(values.get("creationRequested"));
        String type = values.get("taskType") instanceof String text
                && ("EXPORT".equals(text) || "IMPORT".equals(text)) ? text : null;
        return new CreateTaskIntent(creation, type);
    }

    public static boolean isPrerequisiteReadTool(String name) {
        return switch (StringUtils.defaultString(name)) {
            case AiToolNames.LIST_CONFIG_DEFS, AiToolNames.GET_CONFIG_DEF, AiToolNames.LIST_TASKS,
                 AiToolNames.GET_WORKSPACE_STATE, AiToolNames.UI_SNAPSHOT, "read_tool_result", "kb_search",
                 "kb_read_doc", "kb_lookup_term" -> true;
            default -> false;
        };
    }

    public static boolean isToolAllowed(String name, AiContext context) {
        CreateTaskIntent intent = fromContext(context);
        if (intent.isCreationRequested() && intent.taskType() != null && isTerminalTask(context)) {
            return AiToolNames.CREATE_TASK.equals(name);
        }
        return isPrerequisiteReadAllowed(name, context) && isExistingTaskActionAllowed(name, context);
    }

    private static boolean isPrerequisiteReadAllowed(String name, AiContext context) {
        return !isPrerequisiteReadTool(name) || !fromContext(context).isCreationRequested();
    }

    private static boolean isExistingTaskActionAllowed(String name, AiContext context) {
        return !isExistingTaskActionTool(name) || !fromContext(context).isCreationRequested()
                || !isTerminalTask(context);
    }

    private static boolean isExistingTaskActionTool(String name) {
        return switch (StringUtils.defaultString(name)) {
            case AiToolNames.START_EXPORT, AiToolNames.START_PRECHECK, AiToolNames.START_IMPORT,
                 AiToolNames.START_PUBLISH -> true;
            default -> false;
        };
    }

    public static String withTaskType(String argumentsJson, String taskType) {
        try {
            JsonNode parsed = MAPPER.readTree(argumentsJson);
            if (!(parsed instanceof ObjectNode root)) {
                return argumentsJson;
            }
            root.put("type", taskType);
            return MAPPER.writeValueAsString(root);
        } catch (Exception ex) {
            return argumentsJson;
        }
    }

    private Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("creationRequested", this.isCreationRequested);
        if (this.taskType != null) {
            out.put("taskType", this.taskType);
        }
        return out;
    }
}
