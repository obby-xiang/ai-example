package com.example.configmgr.ai.context;

/**
 * 预算策略（B2）：显式扣减得到 B，再取 T=min(0.8W,B)。
 * 不包含任何并发配额或限流；q/h/m 仅用于压缩收益判断。
 */
public final class BudgetPolicy {

    public record UsageAnchor(Long promptTokens) {
    }

    /**
     * 压缩成本参数（03 §4.3）。价格以主模型输入价为 1 的相对单位表示。
     */
    public record Cost(long movedTokens, long summaryInputTokens, long summaryOutputTokens,
                       long compressedTokens, double cacheReadMultiplier,
                       double cacheWriteMultiplier, double summaryOutputPriceRatio,
                       double fixedCost) {

        public static Cost defaults() {
            return new Cost(10_000, 100, 10, 0, 0.1d, 1.0d, 4.0d, 0.0d);
        }
    }

    public record BudgetConfig(int windowTokens, int outputReserve, int systemTokens,
                               int toolsTokens, int businessTokens, int reasoningTokens,
                               int safeTokens, int q, int h, int m, Cost cost) {

        public BudgetConfig(int windowTokens, int outputReserve, int systemTokens,
                            int toolsTokens, int businessTokens, int reasoningTokens,
                            int safeTokens, int q, int h, int m) {
            this(windowTokens, outputReserve, systemTokens, toolsTokens, businessTokens,
                    reasoningTokens, safeTokens, q, h, m, Cost.defaults());
        }
    }

    public record BudgetDecision(int P, int T, int B, int q, int h, int m,
                                 boolean worthCompacting, boolean shouldCompact,
                                 boolean needsRecalibration) {
    }

    public BudgetDecision evaluate(UsageAnchor usage, BudgetConfig cfg) {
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
        int threshold = Math.min((int) Math.floor(0.8d * cfg.windowTokens()), available);
        if (threshold < 0.3d * cfg.windowTokens()) {
            throw new IllegalArgumentException("threshold must be at least 0.3W");
        }
        int prompt = usage == null || usage.promptTokens() == null
                ? -1 : Math.toIntExact(usage.promptTokens());
        boolean needsRecalibration = prompt < 0;
        boolean over = !needsRecalibration && prompt > threshold;
        boolean worth = over && worthCompacting(cfg);
        return new BudgetDecision(prompt, threshold, available, cfg.q(), cfg.h(), cfg.m(),
                worth, worth, needsRecalibration);
    }

    /**
     * 03 §4.3：m·Δ·ρ_eff > S_in·q + S_out·p_out^S + I'_k·(ρ_w−ρ_r) + λ。
     */
    private static boolean worthCompacting(BudgetConfig cfg) {
        Cost cost = cfg.cost();
        double rhoEffective = cfg.h() * cost.cacheReadMultiplier() + (1.0d - cfg.h());
        double left = cfg.m() * cost.movedTokens() * rhoEffective;
        double cacheRebuild = cfg.h() > 0
                ? cost.compressedTokens() * (cost.cacheWriteMultiplier() - cost.cacheReadMultiplier())
                : 0.0d;
        double right = cost.summaryInputTokens() * cfg.q()
                + cost.summaryOutputTokens() * cost.summaryOutputPriceRatio()
                + cacheRebuild + cost.fixedCost();
        return left > right;
    }
}
