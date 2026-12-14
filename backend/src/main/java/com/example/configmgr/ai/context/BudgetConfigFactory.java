package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import org.apache.commons.lang3.StringUtils;

/**
 * B7 生产预算配置组装入口：W 只来自 {@link ContextLimitResolver} 的显式解析结果，O 必须等于本次请求
 * 显式 max_tokens 冻结值 8192；C_sys/C_tools/C_biz/C_reason 使用真实投影/估算扣减；价格必须来自
 * 显式可审计配置（缺失时 cost=null，由 {@link BudgetPolicy} 记 RECALIBRATION_REQUIRED）。
 */
public final class BudgetConfigFactory {

    public static final int FROZEN_OUTPUT_RESERVE = 8192;
    public static final int FROZEN_SAFE_TOKENS = 8192;
    public static final int FROZEN_BUSINESS_MAX_TOKENS = 8192;

    private BudgetConfigFactory() {
    }

    public record Assembled(BudgetPolicy.BudgetConfig config, boolean costConfigured, String calibrationReason) {
    }

    public static Assembled assemble(AiProperties.Context properties, ContextLimitResolver.ResolveResult resolved,
                                     Integer explicitMaxTokens, int systemTokens, int toolsTokens,
                                     int businessTokens, int reasoningTokens, int promptDeltaTokens) {
        if (properties == null) {
            throw new IllegalArgumentException("AiProperties.Context is required");
        }
        if (resolved == null || resolved.limitTokens() <= 0) {
            throw new IllegalStateException("context window W is unknown/unresolved; compression cannot be assembled");
        }
        if (explicitMaxTokens == null || explicitMaxTokens <= 0) {
            throw new IllegalArgumentException("explicit max_tokens is required for output reserve O");
        }
        if (explicitMaxTokens != FROZEN_OUTPUT_RESERVE) {
            throw new IllegalArgumentException("output reserve O must equal frozen 8192 (current = "
                    + explicitMaxTokens + ")");
        }
        if (properties.getOutputReserveTokens() != FROZEN_OUTPUT_RESERVE
                || properties.getSafeTokens() != FROZEN_SAFE_TOKENS
                || properties.getBusinessMaxTokens() != FROZEN_BUSINESS_MAX_TOKENS) {
            throw new IllegalStateException("frozen budget values changed: O=" + properties.getOutputReserveTokens()
                    + " C_safe=" + properties.getSafeTokens() + " C_biz=" + properties.getBusinessMaxTokens());
        }
        if (businessTokens < 0 || businessTokens > FROZEN_BUSINESS_MAX_TOKENS) {
            throw new IllegalArgumentException("business tokens C_biz must be within [0,8192] (current = "
                    + businessTokens + ")");
        }
        if (systemTokens < 0 || toolsTokens < 0 || reasoningTokens < 0) {
            throw new IllegalArgumentException("token components must be non-negative");
        }
        PriceResult price = price(properties);
        BudgetPolicy.BudgetConfig config = new BudgetPolicy.BudgetConfig(resolved.limitTokens(),
                FROZEN_OUTPUT_RESERVE, systemTokens, toolsTokens, businessTokens, reasoningTokens,
                FROZEN_SAFE_TOKENS, promptDeltaTokens, properties.getQ(), properties.getH(), properties.getM(),
                price.cost());
        return new Assembled(config, price.cost() != null, price.reason());
    }

    /**
     * 把 dry-run 得到的真实 Δ/S_in/S_out/I'_k 写回预算配置（价格倍率来自显式配置）。
     */
    public static BudgetPolicy.BudgetConfig withDryRunCost(BudgetPolicy.BudgetConfig template,
                                                           CompactionPlanner.DryRun dryRun) {
        if (template == null || dryRun == null) {
            throw new IllegalArgumentException("template and dryRun are required");
        }
        return new BudgetPolicy.BudgetConfig(template.windowTokens(), template.outputReserve(),
                template.systemTokens(), template.toolsTokens(), template.businessTokens(),
                template.reasoningTokens(), template.safeTokens(), template.promptDeltaTokens(),
                template.q(), template.h(), template.m(), dryRun.completeCost(template.cost()));
    }

    private record PriceResult(BudgetPolicy.Cost cost, String reason) {
    }

    private static PriceResult price(AiProperties.Context properties) {
        if (StringUtils.isBlank(properties.getCostPriceSource())) {
            return new PriceResult(null, "PRICE_SOURCE_MISSING");
        }
        if (properties.getCacheReadMultiplier() == null || properties.getCacheWriteMultiplier() == null
                || properties.getSummaryOutputPriceRatio() == null || properties.getFixedCost() == null) {
            return new PriceResult(null, "PRICE_INCOMPLETE");
        }
        BudgetPolicy.Cost cost = new BudgetPolicy.Cost(0L, 0L, 0L, 0L,
                properties.getCacheReadMultiplier(), properties.getCacheWriteMultiplier(),
                properties.getSummaryOutputPriceRatio(), properties.getFixedCost());
        if (!cost.isUsable()) {
            return new PriceResult(null, "PRICE_INVALID");
        }
        return new PriceResult(cost, null);
    }
}
