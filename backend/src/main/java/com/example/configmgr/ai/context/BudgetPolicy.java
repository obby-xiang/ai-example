package com.example.configmgr.ai.context;

/**
 * 预算策略（B2）：显式扣减得到 B，再取 T=min(0.8W,B)。
 * 不包含任何并发配额或限流；q/h/m 仅用于压缩收益判断。
 */
public final class BudgetPolicy {

    public record UsageAnchor(Long promptTokens, Long cachedTokens, boolean originallyCached,
                              Integer estimatedPromptTokens) {

        public UsageAnchor(Long promptTokens, Long cachedTokens, boolean originallyCached) {
            this(promptTokens, cachedTokens, originallyCached, null);
        }

        public UsageAnchor(Long promptTokens) {
            this(promptTokens, null, false, null);
        }

        public UsageAnchor(Long promptTokens, Long cachedTokens) {
            this(promptTokens, cachedTokens, cachedTokens != null && cachedTokens > 0L, null);
        }

        public UsageAnchor withEstimatedPromptTokens(int estimated) {
            return new UsageAnchor(this.promptTokens, this.cachedTokens, this.originallyCached, estimated);
        }
    }

    /**
     * 压缩成本参数（03 §4.3）。价格以主模型输入价为 1 的相对单位表示；
     * 生产必须显式注入可审计/实测值，不提供演示默认值。字段任一非法（null、负数、NaN/无穷）视为缺失。
     */
    public record Cost(long movedTokens, long summaryInputTokens, long summaryOutputTokens,
                       long compressedTokens, double cacheReadMultiplier,
                       double cacheWriteMultiplier, double summaryOutputPriceRatio,
                       double fixedCost) {

        boolean isUsable() {
            return movedTokens >= 0L && summaryInputTokens >= 0L && summaryOutputTokens >= 0L
                    && compressedTokens >= 0L
                    && Double.isFinite(cacheReadMultiplier) && cacheReadMultiplier >= 0.0d
                    && Double.isFinite(cacheWriteMultiplier) && cacheWriteMultiplier >= 0.0d
                    && Double.isFinite(summaryOutputPriceRatio) && summaryOutputPriceRatio >= 0.0d
                    && Double.isFinite(fixedCost) && fixedCost >= 0.0d;
        }
    }

    /**
     * 预算配置：{@code promptDeltaTokens} 是本次请求相对真实 usage 锚点的增量/减量（新增工具结果、
     * 当前输入、全量历史 reasoning、业务/pending、摘要等为正，步骤 1/压缩节省为负）；{@code P} 只在
     * 锚点上叠加该变化，缺锚点仍不猜测。
     */
    public record BudgetConfig(int windowTokens, int outputReserve, int systemTokens,
                               int toolsTokens, int businessTokens, int reasoningTokens,
                               int safeTokens, int promptDeltaTokens, double q, double h, int m, Cost cost) {
    }

    public record BudgetDecision(int P, int T, int B, double q, double h, int m,
                                 boolean worthCompacting, boolean shouldCompact,
                                 boolean needsRecalibration) {
    }

    public BudgetDecision evaluate(UsageAnchor usage, BudgetConfig cfg) {
        if (cfg == null) {
            throw new IllegalArgumentException("budget config is required");
        }
        int available = availableBudget(cfg);
        int threshold = threshold(cfg, available);
        validateCostInputs(cfg);
        int prompt = promptTokens(usage, cfg.promptDeltaTokens());
        boolean missingAnchor = prompt < 0;
        boolean costUsable = cfg.cost() != null && cfg.cost().isUsable();
        boolean needsRecalibration = missingAnchor || !costUsable;
        boolean over = !missingAnchor && prompt > threshold;
        boolean worth = over && costUsable && worthCompacting(cfg, usage);
        return new BudgetDecision(prompt, threshold, available, cfg.q(), cfg.h(), cfg.m(),
                worth, worth, needsRecalibration);
    }

    private static int availableBudget(BudgetConfig cfg) {
        if (cfg.windowTokens() <= 0 || cfg.outputReserve() <= 0
                || cfg.outputReserve() + cfg.safeTokens() >= cfg.windowTokens()) {
            throw new IllegalArgumentException("invalid window/output/safe budget");
        }
        int available = cfg.windowTokens() - cfg.outputReserve() - cfg.systemTokens()
                - cfg.toolsTokens() - cfg.businessTokens() - cfg.reasoningTokens()
                - cfg.safeTokens();
        if (available <= 0) {
            throw new IllegalArgumentException("available budget must be positive");
        }
        return available;
    }

    private static int threshold(BudgetConfig cfg, int available) {
        int threshold = Math.min((int) Math.floor(0.8d * cfg.windowTokens()), available);
        if (threshold < 0.3d * cfg.windowTokens()) {
            throw new IllegalArgumentException("threshold must be at least 0.3W");
        }
        return threshold;
    }

    private static void validateCostInputs(BudgetConfig cfg) {
        if (!Double.isFinite(cfg.q()) || cfg.q() < 0.0d
                || !Double.isFinite(cfg.h()) || cfg.h() < 0.0d || cfg.h() > 1.0d
                || cfg.m() < 0) {
            throw new IllegalArgumentException("invalid q/h/m cost inputs");
        }
    }

    private static int promptTokens(UsageAnchor usage, int promptDeltaTokens) {
        Long anchor = usage == null ? null : usage.promptTokens();
        if (anchor == null || anchor < 0L) {
            return -1;
        }
        long prompt = anchor + promptDeltaTokens;
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, prompt));
    }

    /**
     * 03 §4.3：m·Δ·ρ_eff > S_in·q + S_out·p_out^S + I'_k·(ρ_w−ρ_r)·1[originallyCached] + λ。
     */
    private static boolean worthCompacting(BudgetConfig cfg, UsageAnchor usage) {
        Cost cost = cfg.cost();
        double rhoEffective = cfg.h() * cost.cacheReadMultiplier() + (1.0d - cfg.h());
        double left = cfg.m() * cost.movedTokens() * rhoEffective;
        boolean originallyCached = usage != null && usage.originallyCached();
        double cacheRebuild = originallyCached
                ? cost.compressedTokens() * (cost.cacheWriteMultiplier() - cost.cacheReadMultiplier())
                : 0.0d;
        double right = cost.summaryInputTokens() * cfg.q()
                + cost.summaryOutputTokens() * cost.summaryOutputPriceRatio()
                + cacheRebuild + cost.fixedCost();
        return left > right;
    }
}
