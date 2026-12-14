package com.example.configmgr.ai.context;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetPolicyTest {

    private static final BudgetPolicy.Cost DEFAULT_TEST_COST = new BudgetPolicy.Cost(
            10_000, 100, 10, 0, 0.1d, 1.0d, 4.0d, 0.0d);

    private final BudgetPolicy policy = new BudgetPolicy();

    private static BudgetPolicy.BudgetConfig cfg(double q, double h, int m) {
        return new BudgetPolicy.BudgetConfig(10_000, 1_000, 500, 500, 500, 500, 500,
                0, q, h, m, DEFAULT_TEST_COST);
    }

    @Test
    void overThresholdCompactsWithCostInputsAndNoUndefinedS() {
        BudgetPolicy.BudgetConfig cfg = cfg(1.0d, 0.0d, 10);

        BudgetPolicy.BudgetDecision decision = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(7_000L), cfg);

        assertThat(decision.P()).isEqualTo(7_000);
        assertThat(decision.shouldCompact()).isTrue();
        assertThat(decision.worthCompacting()).isTrue();
        assertThat(decision.q()).isEqualTo(1.0d);
        assertThat(decision.h()).isZero();
        assertThat(decision.m()).isEqualTo(10);
        assertThat(BudgetPolicy.BudgetDecision.class.getRecordComponents())
                .extracting(component -> component.getName())
                .doesNotContain("S");
    }

    @Test
    void promptIsAnchorPlusCurrentRequestDeltaAndNeverRawAnchor() {
        BudgetPolicy.BudgetConfig added = new BudgetPolicy.BudgetConfig(10_000, 1_000, 500, 500, 500, 500, 500,
                500, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(7_000L), added).P()).isEqualTo(7_500);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(7_000L), added).shouldCompact()).isTrue();

        BudgetPolicy.BudgetConfig saved = new BudgetPolicy.BudgetConfig(10_000, 1_000, 500, 500, 500, 500, 500,
                -2_000, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(7_000L), saved).P()).isEqualTo(5_000);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(7_000L), saved).shouldCompact()).isFalse();

        BudgetPolicy.BudgetDecision missing = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor((Long) null), added);
        assertThat(missing.P()).isEqualTo(-1);
        assertThat(missing.needsRecalibration()).isTrue();
        assertThat(missing.shouldCompact()).isFalse();
    }

    @Test
    void costInputsChangeWorthCompacting() {
        BudgetPolicy.Cost cost = new BudgetPolicy.Cost(
                100, 100, 10, 0, 0.0d, 1.0d, 4.0d, 0.0d);
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 0, 1.0d, 0.0d, 10, cost);
        BudgetPolicy.UsageAnchor usage = new BudgetPolicy.UsageAnchor(7_000L);

        assertThat(this.policy.evaluate(usage, cfg).worthCompacting()).isTrue();

        BudgetPolicy.BudgetConfig expensiveSummary = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 0, 100.0d, 0.0d, 10, cost);
        assertThat(this.policy.evaluate(usage, expensiveSummary).worthCompacting()).isFalse();

        BudgetPolicy.BudgetConfig fullyCached = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 0, 1.0d, 1.0d, 10, cost);
        assertThat(this.policy.evaluate(usage, fullyCached).worthCompacting()).isFalse();

        BudgetPolicy.BudgetConfig shortLived = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 0, 1.0d, 0.0d, 1, cost);
        assertThat(this.policy.evaluate(usage, shortLived).worthCompacting()).isFalse();
    }

    @Test
    void cacheRebuildCostAppliesOnlyWhenOriginallyCached() {
        BudgetPolicy.Cost cold = new BudgetPolicy.Cost(
                10, 0, 0, 1_000, 0.0d, 1.0d, 1.0d, 0.0d);
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 500, 500, 500, 500, 500, 0, 1.0d, 0.0d, 1, cold);
        assertThat(this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(7_000L, 0L, false), cfg).worthCompacting()).isTrue();
        assertThat(this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(7_000L, 500L, true), cfg).worthCompacting()).isFalse();
    }

    @Test
    void budgetBoundaryAndInvalidWindowAreRejected() {
        BudgetPolicy.BudgetConfig nonPositiveBudget = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 9_000, 0, 0, 0, 100, 0, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), nonPositiveBudget))
                .isInstanceOf(IllegalArgumentException.class);

        BudgetPolicy.BudgetConfig tooSmallThreshold = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 3_000, 3_000, 1_000, 0, 0, 0, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), tooSmallThreshold))
                .isInstanceOf(IllegalArgumentException.class);

        BudgetPolicy.BudgetConfig valid = cfg(1.0d, 0.0d, 10);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(6_500L), valid)
                .shouldCompact()).isFalse();
    }

    @Test
    void invalidConfigurationWithNonPositiveBudgetIsRejected() {
        BudgetPolicy.BudgetConfig cfg = new BudgetPolicy.BudgetConfig(
                1_000, 1_000, 100, 100, 100, 100, 100, 0, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), cfg))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingUsageRequiresRecalibrationAndBelowThresholdDoesNotCompact() {
        BudgetPolicy.BudgetConfig cfg = cfg(1.0d, 0.0d, 10);

        BudgetPolicy.BudgetDecision missing = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor((Long) null), cfg);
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
        BudgetPolicy.BudgetConfig cfg = cfg(1.0d, 0.0d, 10);
        BudgetPolicy.BudgetDecision decision = this.policy.evaluate(
                new BudgetPolicy.UsageAnchor(6_000L), cfg);

        assertThat(decision.B()).isEqualTo(6_500);
        assertThat(decision.T()).isEqualTo(6_500);

        BudgetPolicy.BudgetConfig largerBudget = new BudgetPolicy.BudgetConfig(
                10_000, 1_000, 100, 100, 100, 100, 100, 0, 1.0d, 0.0d, 10, DEFAULT_TEST_COST);
        assertThat(this.policy.evaluate(new BudgetPolicy.UsageAnchor(1L), largerBudget).T())
                .isEqualTo(8_000);
    }
}
