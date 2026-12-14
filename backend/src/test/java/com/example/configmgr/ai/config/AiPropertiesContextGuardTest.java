package com.example.configmgr.ai.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 上下文配置的启动期校验（冻结预算 + 摘要配置）。
 */
class AiPropertiesContextGuardTest {

	private static AiProperties props() {
		return new AiProperties();
	}

	/** 默认配置必须能过闸（防"加了校验把默认值判死"）。 */
	@Test
	void defaultsPass() {
		AiProperties properties = props();
		assertThatCode(properties::verifyContext).doesNotThrowAnyException();
	}

	/** 冻结预算 8192/8192/8192 不得被配置改写。 */
	@Test
	void frozenBudgetValuesMustNotChange() {
		AiProperties properties = props();
		properties.getContext().setOutputReserveTokens(4096);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("frozen budget values changed");
	}

	/** q 必须有限且 >= 0。 */
	@Test
	void qMustBeFiniteAndNonNegative() {
		AiProperties properties = props();
		properties.getContext().setQ(-0.1d);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("app.ai.context.q");
	}

	/** h 必须有限且落在 [0,1]。 */
	@Test
	void hMustBeInUnitInterval() {
		AiProperties properties = props();
		properties.getContext().setH(1.1d);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("app.ai.context.h");
	}

	/** m 必须 >= 0。 */
	@Test
	void mMustBeNonNegative() {
		AiProperties properties = props();
		properties.getContext().setM(-1);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("app.ai.context.m");
	}

	/** 配置了显式价格时必须给出来源，避免无法解释成本。 */
	@Test
	void explicitPricesRequireCostPriceSource() {
		AiProperties properties = props();
		properties.getContext().setFixedCost(0.01d);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("costPriceSource");
	}

	/** 摘要超时 0：摘要永不超时。 */
	@Test
	void summaryTimeoutMustBePositive() {
		AiProperties properties = props();
		properties.getContext().setSummaryTimeout(Duration.ZERO);

		assertThatThrownBy(properties::verifyContext).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("summary-timeout");
	}

}
