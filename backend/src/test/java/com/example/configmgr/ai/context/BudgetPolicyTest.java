package com.example.configmgr.ai.context;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetPolicyTest {

    private final BudgetPolicy policy = new BudgetPolicy();

    @Test
    void overThresholdCompactsWithCostInputsAndNoUndefinedS() {
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 10);

        BudgetPolicy.BudgetDecision decision = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(7_000L), cfg);

        assertThat(decision.P()).isEqualTo(7_000);
        assertThat(decision.shouldCompact()).isTrue();
        assertThat(decision.worthCompacting()).isTrue();
        assertThat(decision.q()).isEqualTo(1);
        assertThat(decision.h()).isZero();
        assertThat(decision.m()).isEqualTo(10);
        assertThat(BudgetPolicy.BudgetDecision.class.getRecordComponents())
                .extracting(component -> component.getName())
                .doesNotContain("S");
    }

    @Test
    void costInputsChangeWorthCompacting() {
        BudgetPolicy.Cost cost = new BudgetPolicy.Cost(
                100, 100, 10, 0, 0.0d, 1.0d, 4.0d, 0.0d);
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 10, cost);
        BudgetPolicy.UsageAnchor usage = new BudgetPolicy.UsageAnchor(7_000L);

        assertThat(this.policy.evaluate(usage, cfg).worthCompacting()).isTrue();

        BudgetPolicy.BudgetConfig expensiveSummary = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 100, 0, 10, cost);
        assertThat(this.policy.evaluate(usage, expensiveSummary).worthCompacting()).isFalse();

        BudgetPolicy.BudgetConfig fullyCached = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 1, 10, cost);
        assertThat(this.policy.evaluate(usage, fullyCached).worthCompacting()).isFalse();

        BudgetPolicy.BudgetConfig shortLived = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 1, cost);
        assertThat(this.policy.evaluate(usage, shortLived).worthCompacting()).isFalse();
    }

    @Test
    void cacheRebuildCostAppliesOnlyWhenOriginallyCached() {
        BudgetPolicy.Cost cold = new BudgetPolicy.Cost(
                10, 0, 0, 1_000, 0.0d, 1.0d, 1.0d, 0.0d);
        BudgetPolicy.BudgetConfig coldCfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 1, cold);
        BudgetPolicy.UsageAnchor usage = new BudgetPolicy.UsageAnchor(7_000L);
        assertThat(this.policy.evaluate(usage, coldCfg).worthCompacting()).isTrue();

        BudgetPolicy.BudgetConfig cachedCfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 1, 1, cold);
        assertThat(this.policy.evaluate(usage, cachedCfg).worthCompacting()).isFalse();
    }

    @Test
    void budgetBoundaryAndInvalidWindowAreRejected() {
        BudgetPolicy.BudgetConfig nonPositiveBudget = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 9_000, 0, 0, 0, 100, 1, 0, 10);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), nonPositiveBudget))
                .isInstanceOf(IllegalArgumentException.class);

        BudgetPolicy.BudgetConfig tooSmallThreshold = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 3_000, 3_000, 1_000, 0, 0, 1, 0, 10);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), tooSmallThreshold))
                .isInstanceOf(IllegalArgumentException.class);

        BudgetPolicy.BudgetConfig valid = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 10);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(6_500L), valid)
                .shouldCompact()).isFalse();
    }

    @Test
    void invalidConfigurationWithNonPositiveBudgetIsRejected() {
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                1_000, 1_000, 100, 100, 100, 100, 100, 1, 0, 10);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), cfg))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingUsageRequiresRecalibrationAndBelowThresholdDoesNotCompact() {
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 10);

        BudgetPolicy.BudgetDecision missing = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(null), cfg);
        assertThat(missing.needsRecalibration()).isTrue();
        assertThat(missing.shouldCompact()).isFalse();
        assertThat(missing.P()).isEqualTo(-1);

        BudgetPolicy.BudgetDecision below = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(6_500L), cfg);
        assertThat(below.shouldCompact()).isFalse();
        assertThat(below.worthCompacting()).isFalse();
    }

    @Test
    void thresholdIsMinOfPointEightWindowAndAvailableBudget() {
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 1, 0, 10);

        BudgetPolicy.BudgetDecision decision = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(6_000L), cfg);

        assertThat(decision.B()).isEqualTo(6_500);
        assertThat(decision.T()).isEqualTo(6_500);

        BudgetPolicy.BudgetConfig largerBudget = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 100, 100, 100, 100, 100, 1, 0, 10);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), largerBudget).T())
                .isEqualTo(8_000);
    }
}
