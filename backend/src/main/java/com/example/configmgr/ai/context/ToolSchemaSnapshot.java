package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.ProtocolJson;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 主请求工具 schema 与 options 的不可变快照：摘要请求与投影携带同一份有序完整 schema/options，
 * 不能只传工具名称。
 */
public record ToolSchemaSnapshot(List<ToolSchema> schemas, List<ToolCallback> callbacks,
                                 String model, Double temperature, Double topP, Integer maxTokens,
                                 Map<String, Object> extraBody, String reasoningEffort,
                                 Boolean internalToolExecutionEnabled, Set<String> toolNames) {

    public record ToolSchema(String name, String description, String inputSchema) {
    }

    public ToolSchemaSnapshot {
        schemas = schemas == null ? List.of() : List.copyOf(schemas);
        callbacks = callbacks == null ? List.of() : List.copyOf(callbacks);
        extraBody = immutableMap(extraBody);
        toolNames = toolNames == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(toolNames));
    }

    public static ToolSchemaSnapshot empty() {
        return new ToolSchemaSnapshot(List.of(), List.of(), null, null, null, null, Map.of(), null, null, Set.of());
    }

    public static ToolSchemaSnapshot of(List<ToolCallback> callbacks, OpenAiChatOptions options) {
        List<ToolCallback> sourceCallbacks = callbacks == null && options != null ? options.getToolCallbacks() : callbacks;
        List<ToolCallback> frozenCallbacks = sourceCallbacks == null ? List.of() : List.copyOf(sourceCallbacks);
        List<ToolSchema> schemas = new ArrayList<>(frozenCallbacks.size());
        Set<String> optionNames = options == null || options.getToolNames() == null
                ? Set.of() : new LinkedHashSet<>(options.getToolNames());
        for (ToolCallback callback : frozenCallbacks) {
            if (callback == null || callback.getToolDefinition() == null) {
                continue;
            }
            var definition = callback.getToolDefinition();
            schemas.add(new ToolSchema(definition.name(), definition.description(), definition.inputSchema()));
        }
        return new ToolSchemaSnapshot(schemas, frozenCallbacks,
                options == null ? null : options.getModel(),
                options == null ? null : options.getTemperature(),
                options == null ? null : options.getTopP(),
                options == null ? null : options.getMaxTokens(),
                options == null ? Map.of() : options.getExtraBody(),
                options == null ? null : options.getReasoningEffort(),
                options == null ? null : options.getInternalToolExecutionEnabled(),
                optionNames);
    }

    public static ToolSchemaSnapshot ofNames(List<String> names) {
        List<ToolSchema> schemas = new ArrayList<>();
        for (String name : names == null ? List.<String>of() : names) {
            schemas.add(new ToolSchema(name, "", ""));
        }
        return new ToolSchemaSnapshot(schemas, List.of(), null, null, null, null, Map.of(), null, null, Set.of());
    }

    public List<String> names() {
        return this.schemas.stream().map(ToolSchema::name).toList();
    }

    public int estimatedTokens() {
        int total = 0;
        for (ToolSchema schema : this.schemas) {
            total += ContextEstimator.estimate(schema.name())
                    + ContextEstimator.estimate(schema.description())
                    + ContextEstimator.estimate(schema.inputSchema());
        }
        return total;
    }

    /**
     * 用于参数/选项相等性/审计的稳定 JSON 表示（协议 JSON，只读 writer）。
     */
    public String optionsJson() {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("model", this.model);
        options.put("temperature", this.temperature);
        options.put("topP", this.topP);
        options.put("maxTokens", this.maxTokens);
        options.put("extraBody", this.extraBody);
        options.put("reasoningEffort", this.reasoningEffort);
        options.put("internalToolExecutionEnabled", this.internalToolExecutionEnabled);
        options.put("toolNames", new ArrayList<>(this.toolNames));
        try {
            return ProtocolJson.WRITER.writeValueAsString(options);
        } catch (Exception ex) {
            throw new IllegalStateException("tool schema options snapshot serialization failed", ex);
        }
    }

    private static Map<String, Object> immutableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (StringUtils.isNotBlank(entry.getKey())) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
