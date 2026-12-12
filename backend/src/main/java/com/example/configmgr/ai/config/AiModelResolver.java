package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProviderModel;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 模型解析的唯一口径。
 *
 * <h2>优先级（高 → 低）</h2>
 * <ol>
 * <li>{@code explicitModelId}：请求侧显式指定的模型（会话级选择与请求体在到达后端前已合并）；</li>
 * <li>{@code ai_model.is_default = true}：该 provider 的默认模型标记；</li>
 * <li>该 provider 第一个 {@code enabled} 模型：没有默认标记时的兜底；</li>
 * <li>{@code settingDefaultModelId}：调用方传入的全局默认（默认目标解析要求
 * {@code default.modelId} 与 {@code default.providerId} 成对精确命中，见
 * {@code AiConfigService#resolveDefault}）；</li>
 * <li>{@code envDefaultModelId}：调用方传入的环境兜底（仅 env 合成行使用）。</li>
 * </ol>
 *
 * <p>
 * 默认目标解析、{@code /health} 的 {@code defaultModelId} 与按请求解析共用这一口径；
 * 无状态静态解析避免在 service 间复制优先级。
 */
public final class AiModelResolver {

    private AiModelResolver() {
    }

    /**
     * @param explicitModelId       请求侧显式模型（null/空白 = 没指定）
     * @param providerModels        该 provider 的模型行（顺序即库内顺序：sort_order, id）
     * @param settingDefaultModelId {@code ai_setting['default.modelId']}（null/空白 = 未设置）
     * @param envDefaultModelId     env {@code AI_MODEL}（最终兜底，可为 null）
     * @return 解析出的模型名；全部为空时返回 null（调用方决定怎么报错）
     */
    public static String resolve(String explicitModelId, Collection<AiProviderModel> providerModels,
                                 String settingDefaultModelId, String envDefaultModelId) {
        if (StringUtils.isNotBlank(explicitModelId)) {
            return StringUtils.trim(explicitModelId);
        }
        Collection<AiProviderModel> models = ObjectUtils.getIfNull(providerModels, List.of());
        Optional<AiProviderModel> flagged = models.stream()
                .filter(AiProviderModel::isEnabled)
                .filter(AiProviderModel::isDefault)
                .findFirst();
        if (flagged.isPresent()) {
            return flagged.get().getModelId();
        }
        Optional<AiProviderModel> firstEnabled = models.stream().filter(AiProviderModel::isEnabled).findFirst();
        if (firstEnabled.isPresent()) {
            return firstEnabled.get().getModelId();
        }
        if (StringUtils.isNotBlank(settingDefaultModelId)) {
            return StringUtils.trim(settingDefaultModelId);
        }
        return StringUtils.isNotBlank(envDefaultModelId) ? StringUtils.trim(envDefaultModelId) : null;
    }
}
