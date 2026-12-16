package com.example.configmgr.ai.web.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code GET /api/ai/models} 的一行（设计稿 §3.5：「对话面板用」的跨 provider 可用模型）。
 *
 * <h2>只列<b>此刻真的能选</b>的模型</h2>
 * 三个条件同时成立才出现：provider {@code enabled}、key 可解析、模型行 {@code enabled}。
 * 面板因此不需要再做任何"这个能不能用"的判断 —— 列表即真值（"选了却打不通"是最糟的交互）。
 *
 * <h2>与设置页同口径</h2>
 * 与 {@link ModelView} 共享同一组模型字段；能力位不再配置，工具披露与推理回放由运行时真实响应决定。
 *
 * @param providerId 库内 id；{@code null} = env 合成行（尚未落库）
 * @param modelId    请求 {@code /api/ai/chat} 时要回填的值
 * @param isDefault  该 provider 的 {@code is_default} 标记（面板后缀用）
 */
public record AvailableModelView(
        @JsonProperty("providerId") @JsonFormat(shape = JsonFormat.Shape.STRING) Long providerId,
        @JsonProperty("providerCode") String providerCode, @JsonProperty("providerName") String providerName,
        @JsonProperty("modelId") String modelId, @JsonProperty("displayName") String displayName,
        @JsonProperty("maxContext") Integer maxContext, @JsonProperty("maxOutput") Integer maxOutput,
        @JsonProperty("isDefault") boolean isDefault) {
}
