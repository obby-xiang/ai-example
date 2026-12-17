package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.ProtocolJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.CaseFormat;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Map;

/**
 * {@code done} 帧 usage 的可选维度扩展（DC-14 T8 / R11-1）：{@code cachedTokens} 与
 * {@code reasoningTokens} —— 为成本核算留口（缓存命中量直接对应折扣计价，推理 token
 * 是推理型模型的独立计费维度）。
 *
 * <h2>为什么读取协议 JSON 树</h2>
 * 官方 {@code org.springframework.ai.chat.metadata.Usage} 接口（1.1.7 实测）只有
 * {@code promptTokens / completionTokens / totalTokens / getNativeUsage()} —— 缓存与推理维度
 * 在<b>各家实现的 native usage</b> 里（OpenAI 兼容：{@code OpenAiApi.Usage} 的
 * {@code promptTokensDetails().cachedTokens()} 与 {@code completionTokenDetails().reasoningTokens()}；
 * DeepSeek 另在顶层给 {@code prompt_cache_hit_tokens}）。本类通过
 * {@link ProtocolJson#treeOf(Object)} 把 native usage 转为协议 JSON 树后逐跳读取
 * （原键 → snake → camel），缺失或显式 null 静默继续，避免因某个字段不存在而整轮失败。
 *
 * <h2>无则省略（T8 的字段契约）</h2>
 * 拿不到就不写该键 —— 前端按"可选字段"解析，写 {@code null} 反而会让展示层纠结
 * "是 0 还是未知"。本类任何异常都不外抛：用量维度是<b>观测</b>，不能影响轮次本身。
 */
@Slf4j
public final class UsageDetails {

    /**
     * 缓存命中 token 数（键名与 T8 约定一致）。
     */
    public static final String CACHED_TOKENS = "cachedTokens";

    /**
     * 推理 token 数。
     */
    public static final String REASONING_TOKENS = "reasoningTokens";

    private UsageDetails() {
    }

    /**
     * 把 native usage 里的可选维度补进 usage Map（取不到则不加键）。
     *
     * @param usage       已装好基础三维度的可变 Map（null 时什么也不做）
     * @param nativeUsage {@code Usage#getNativeUsage()} 的返回值（可能是任意厂商类型或 Map）
     */
    public static void enrich(Map<String, Object> usage, Object nativeUsage) {
        if (usage == null || nativeUsage == null) {
            return;
        }
        try {
            JsonNode root = ProtocolJson.treeOf(nativeUsage);
            Integer cached = firstInt(root,
                    // OpenAI 兼容（Spring AI 的 OpenAiApi.Usage$PromptTokensDetails）
                    new String[]{"promptTokensDetails", "cachedTokens"},
                    // DeepSeek 顶层字段（各家命名不一，逐路兜底）
                    new String[]{"promptCacheHitTokens"},
                    new String[]{"promptCacheHitTokens", "value"},
                    // 已是 Map 的 native usage
                    new String[]{"prompt_tokens_details", "cached_tokens"},
                    new String[]{"prompt_cache_hit_tokens"});
            if (cached != null) {
                usage.put(CACHED_TOKENS, cached);
            }
            Integer reasoning = firstInt(root,
                    // 注意官方 record 的字段名是 completionTokenDetails（无 Tokens 的 s）
                    new String[]{"completionTokenDetails", "reasoningTokens"},
                    new String[]{"completionTokensDetails", "reasoningTokens"},
                    new String[]{"completion_tokens_details", "reasoning_tokens"},
                    new String[]{"reasoningTokens"});
            if (reasoning != null) {
                usage.put(REASONING_TOKENS, reasoning);
            }
        } catch (Exception ex) {
            log.warn("usage optional dimension extraction failed (turn unaffected)", ex);
        }
    }

    /**
     * 按"路径"逐跳读取协议 JSON 树：每一跳依次尝试原键、snake、camel，缺失或显式 null
     * 都视为缺值；三候选均无值才换下一条路径。末跳转成 int，取不到即返回 null。
     */
    private static Integer firstInt(JsonNode root, String[]... paths) {
        for (String[] path : paths) {
            JsonNode current = root;
            boolean ok = true;
            for (String hop : path) {
                current = hop(current, hop);
                if (current == null) {
                    ok = false;
                    break;
                }
            }
            Integer value = ok ? asInt(current) : null;
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static JsonNode hop(JsonNode source, String name) {
        if (source == null) {
            return null;
        }
        JsonNode direct = source.get(name);
        if (isPresent(direct)) {
            return direct;
        }
        JsonNode snake = source.get(CaseFormat.LOWER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, name));
        if (isPresent(snake)) {
            return snake;
        }
        JsonNode camel = source.get(CaseFormat.LOWER_UNDERSCORE.to(CaseFormat.LOWER_CAMEL, name));
        return isPresent(camel) ? camel : null;
    }

    private static boolean isPresent(JsonNode node) {
        return node != null && !node.isNull();
    }

    private static Integer asInt(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            return value.numberValue().intValue();
        }
        if (value.isTextual()) {
            String text = value.textValue();
            if (StringUtils.isNotBlank(text)) {
                try {
                    return Integer.valueOf(StringUtils.trim(text));
                } catch (NumberFormatException ex) {
                    log.warn("Ignoring non-numeric usage dimension value", ex);
                    return null;
                }
            }
        }
        return null;
    }

}
