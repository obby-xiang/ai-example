package com.example.configmgr.ai.web.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 模型 allowlist 的单行视图（{@code GET /api/ai/providers} 内嵌；批③ 的 {@code GET /api/ai/models}
 * 复用同一字段口径）。
 *
 * <p>
 * {@code maxContext} 是上下文统计专项占用条的分母；工具与推理行为由真实响应决定，不配置能力位。
 */
public record ModelView(@JsonProperty("id") @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
                        @JsonProperty("modelId") String modelId, @JsonProperty("displayName") String displayName,
                        @JsonProperty("maxContext") Integer maxContext, @JsonProperty("maxOutput") Integer maxOutput,
                        @JsonProperty("enabled") boolean enabled, @JsonProperty("isDefault") boolean isDefault,
                        @JsonProperty("sortOrder") int sortOrder) {
}
