package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.ProtocolJson;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.AudioParameters;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.WebSearchOptions;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.WebSearchOptions.UserLocation;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.WebSearchOptions.UserLocation.Approximate;
import org.springframework.ai.openai.api.OpenAiApi.FunctionTool;
import org.springframework.ai.openai.api.OpenAiApi.FunctionTool.Function;
import org.springframework.ai.openai.api.ResponseFormat;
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
 * 不能只传工具名称。options 保存主请求完整 {@link OpenAiChatOptions} 的不可变副本，摘要以完整副本构造请求。
 */
public final class ToolSchemaSnapshot {

    public record ToolSchema(String name, String description, String inputSchema) {
    }

    private final List<ToolSchema> schemas;

    private final List<ToolCallback> callbacks;

    private final Set<String> toolNames;

    private final OpenAiChatOptions options;

    private ToolSchemaSnapshot(List<ToolSchema> schemas, List<ToolCallback> callbacks, Set<String> toolNames,
                               OpenAiChatOptions options) {
        this.schemas = schemas == null ? List.of() : List.copyOf(schemas);
        this.callbacks = callbacks == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(callbacks));
        this.toolNames = toolNames == null ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(toolNames));
        this.options = copyOptions(options);
    }

    public static ToolSchemaSnapshot empty() {
        return new ToolSchemaSnapshot(List.of(), List.of(), Set.of(), defaultOptions());
    }

    public static ToolSchemaSnapshot of(List<ToolCallback> callbacks, OpenAiChatOptions options) {
        List<ToolCallback> sourceCallbacks = callbacks == null && options != null
                ? options.getToolCallbacks() : callbacks;
        List<ToolCallback> frozenCallbacks = sourceCallbacks == null
                ? List.of() : Collections.unmodifiableList(new ArrayList<>(sourceCallbacks));
        List<ToolSchema> schemas = new ArrayList<>(frozenCallbacks.size());
        for (ToolCallback callback : frozenCallbacks) {
            if (callback == null || callback.getToolDefinition() == null) {
                continue;
            }
            var definition = callback.getToolDefinition();
            schemas.add(new ToolSchema(definition.name(), definition.description(), definition.inputSchema()));
        }
        Set<String> optionNames = options == null || options.getToolNames() == null
                ? Set.of() : new LinkedHashSet<>(options.getToolNames());
        OpenAiChatOptions frozenOptions = copyOptions(options);
        if (callbacks != null) {
            frozenOptions.setToolCallbacks(new ArrayList<>(frozenCallbacks));
        }
        frozenOptions.setMaxTokens(BudgetConfigFactory.FROZEN_OUTPUT_RESERVE);
        return new ToolSchemaSnapshot(schemas, frozenCallbacks, optionNames, frozenOptions);
    }

    public static ToolSchemaSnapshot ofNames(List<String> names) {
        List<ToolSchema> schemas = new ArrayList<>();
        for (String name : names == null ? List.<String>of() : names) {
            schemas.add(new ToolSchema(name, "", ""));
        }
        return new ToolSchemaSnapshot(schemas, List.of(), Set.of(), defaultOptions());
    }

    /**
     * 返回保存的完整 options 的全新完整副本，调用方可安全修改自己的副本。
     */
    public OpenAiChatOptions optionsCopy() {
        return copyOptions(this.options);
    }

    public List<ToolSchema> schemas() {
        return this.schemas;
    }

    public List<ToolCallback> callbacks() {
        return this.callbacks;
    }

    public Set<String> toolNames() {
        return this.toolNames;
    }

    public String model() {
        return this.options.getModel();
    }

    public Double temperature() {
        return this.options.getTemperature();
    }

    public Double topP() {
        return this.options.getTopP();
    }

    public Integer maxTokens() {
        return this.options.getMaxTokens();
    }

    public Map<String, Object> extraBody() {
        Map<String, Object> extra = this.options.getExtraBody();
        return extra == null ? new LinkedHashMap<>() : copyMap(extra);
    }

    public String reasoningEffort() {
        return this.options.getReasoningEffort();
    }

    public Boolean internalToolExecutionEnabled() {
        return this.options.getInternalToolExecutionEnabled();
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
        options.put("model", model());
        options.put("temperature", temperature());
        options.put("topP", topP());
        options.put("maxTokens", maxTokens());
        options.put("extraBody", extraBody());
        options.put("reasoningEffort", reasoningEffort());
        options.put("internalToolExecutionEnabled", internalToolExecutionEnabled());
        options.put("toolNames", new ArrayList<>(this.toolNames));
        try {
            return ProtocolJson.WRITER.writeValueAsString(options);
        } catch (Exception ex) {
            throw new IllegalStateException("tool schema options snapshot serialization failed", ex);
        }
    }

    private static OpenAiChatOptions defaultOptions() {
        OpenAiChatOptions options = new OpenAiChatOptions();
        options.setMaxTokens(BudgetConfigFactory.FROZEN_OUTPUT_RESERVE);
        return options;
    }

    private static OpenAiChatOptions copyOptions(OpenAiChatOptions source) {
        OpenAiChatOptions copy = new OpenAiChatOptions();
        if (source == null) {
            return copy;
        }
        copySamplingOptions(source, copy);
        copyToolingOptions(source, copy);
        copyWireOptions(source, copy);
        return copy;
    }

    private static void copySamplingOptions(OpenAiChatOptions source, OpenAiChatOptions copy) {
        copy.setModel(source.getModel());
        copy.setFrequencyPenalty(source.getFrequencyPenalty());
        copy.setLogitBias(copyMap(source.getLogitBias()));
        copy.setLogprobs(source.getLogprobs());
        copy.setTopLogprobs(source.getTopLogprobs());
        copy.setMaxTokens(source.getMaxTokens());
        copy.setMaxCompletionTokens(source.getMaxCompletionTokens());
        copy.setN(source.getN());
        copy.setOutputModalities(copyList(source.getOutputModalities()));
        copy.setOutputAudio(copyAudio(source.getOutputAudio()));
        copy.setPresencePenalty(source.getPresencePenalty());
        copy.setSeed(source.getSeed());
        copy.setStop(copyList(source.getStop()));
        copy.setTemperature(source.getTemperature());
        copy.setTopP(source.getTopP());
        copy.setUser(source.getUser());
        copy.setStore(source.getStore());
        copy.setMetadata(copyMap(source.getMetadata()));
        copy.setServiceTier(source.getServiceTier());
    }

    private static void copyToolingOptions(OpenAiChatOptions source, OpenAiChatOptions copy) {
        copy.setTools(copyTools(source.getTools()));
        copy.setToolChoice(copyToolChoice(source.getToolChoice()));
        copy.setParallelToolCalls(source.getParallelToolCalls());
        if (source.getToolCallbacks() != null) {
            copy.setToolCallbacks(new ArrayList<>(source.getToolCallbacks()));
        }
        if (source.getToolNames() != null) {
            copy.setToolNames(new LinkedHashSet<>(source.getToolNames()));
        }
        copy.setInternalToolExecutionEnabled(source.getInternalToolExecutionEnabled());
        copy.setToolContext(copyMap(source.getToolContext()));
        copy.setHttpHeaders(copyMap(source.getHttpHeaders()));
    }

    private static void copyWireOptions(OpenAiChatOptions source, OpenAiChatOptions copy) {
        copy.setResponseFormat(copyResponseFormat(source.getResponseFormat()));
        if (source.getStreamOptions() != null) {
            copy.setStreamOptions(new StreamOptions(source.getStreamOptions().includeUsage()));
        } else {
            copy.setStreamUsage(source.getStreamUsage());
        }
        copy.setExtraBody(copyMap(source.getExtraBody()));
        copy.setReasoningEffort(source.getReasoningEffort());
        copy.setWebSearchOptions(copyWebSearchOptions(source.getWebSearchOptions()));
        copy.setVerbosity(source.getVerbosity());
        copy.setPromptCacheKey(source.getPromptCacheKey());
        copy.setSafetyIdentifier(source.getSafetyIdentifier());
    }

    private static AudioParameters copyAudio(AudioParameters source) {
        return source == null ? null : new AudioParameters(source.voice(), source.format());
    }

    private static WebSearchOptions copyWebSearchOptions(WebSearchOptions source) {
        if (source == null) {
            return null;
        }
        UserLocation location = source.userLocation();
        UserLocation copiedLocation = null;
        if (location != null) {
            Approximate approximate = location.approximate();
            copiedLocation = new UserLocation(location.type(), approximate == null ? null
                    : new Approximate(approximate.city(), approximate.country(), approximate.region(),
                            approximate.timezone()));
        }
        return new WebSearchOptions(source.searchContextSize(), copiedLocation);
    }

    private static List<FunctionTool> copyTools(List<FunctionTool> source) {
        if (source == null) {
            return null;
        }
        List<FunctionTool> copy = new ArrayList<>(source.size());
        for (FunctionTool tool : source) {
            copy.add(copyTool(tool));
        }
        return copy;
    }

    private static FunctionTool copyTool(FunctionTool source) {
        if (source == null) {
            return null;
        }
        return new FunctionTool(source.getType(), copyFunction(source.getFunction()));
    }

    private static Function copyFunction(Function source) {
        if (source == null) {
            return null;
        }
        Function copy = new Function(source.getDescription(), source.getName(), null, source.getStrict());
        copy.setJsonSchema(source.getJsonSchema());
        copy.setParameters(copyMap(source.getParameters()));
        return copy;
    }

    private static ResponseFormat copyResponseFormat(ResponseFormat source) {
        if (source == null) {
            return null;
        }
        ResponseFormat copy = new ResponseFormat();
        copy.setType(source.getType());
        if (source.getSchema() != null) {
            copy.setSchema(source.getSchema());
        }
        copy.setJsonSchema(copyJsonSchema(source.getJsonSchema()));
        return copy;
    }

    private static ResponseFormat.JsonSchema copyJsonSchema(ResponseFormat.JsonSchema source) {
        if (source == null) {
            return null;
        }
        return ResponseFormat.JsonSchema.builder()
                .name(source.getName())
                .schema(copyMap(source.getSchema()))
                .strict(source.getStrict())
                .build();
    }

    private static Object copyToolChoice(Object source) {
        return deepCopyValue(source);
    }

    private static <T> List<T> copyList(List<T> source) {
        if (source == null) {
            return null;
        }
        return new ArrayList<>(source);
    }

    private static <V> Map<String, V> copyMap(Map<String, V> source) {
        if (source == null) {
            return null;
        }
        Map<String, V> copy = new LinkedHashMap<>();
        for (Map.Entry<String, V> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static <V> V deepCopyValue(V value) {
        if (isImmutableScalar(value)) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(deepCopyValue(entry.getKey()), deepCopyValue(entry.getValue()));
            }
            return (V) copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return (V) copy;
        }
        if (value instanceof Set<?> set) {
            Set<Object> copy = new LinkedHashSet<>();
            for (Object item : set) {
                copy.add(deepCopyValue(item));
            }
            return (V) copy;
        }
        throw new IllegalArgumentException("unsupported mutable options value type: "
                + value.getClass().getName());
    }

    private static boolean isImmutableScalar(Object value) {
        return value == null || value instanceof String || value instanceof Boolean
                || value instanceof Character || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long || value instanceof Float
                || value instanceof Double || value instanceof java.math.BigInteger
                || value instanceof java.math.BigDecimal || value instanceof Enum<?>;
    }
}
