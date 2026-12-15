package com.example.configmgr.perf.production;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionCleanupVerifyTest {

	@Test
	void finalVerifyRequiresCleanedStateAndZeroResidueRecord() {
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, true, true, true, true, true, "cleaned")).isTrue();
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, true, true, false, true, true, "measured")).isFalse();
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, true, true, true, false, true, "cleaned")).isFalse();
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, true, true, true, true, false, "cleaned")).isFalse();
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, false, true, true, true, true, "cleaned")).isFalse();
	}

	@Test
	void preCleanupVerifyAllowsMeasuredState() {
		assertThat(ProductionHarnessMain.verifyScenarioPass(false, true, true, false, false, false, "measured")).isTrue();
		assertThat(ProductionHarnessMain.verifyScenarioPass(false, true, true, false, false, true, "failed")).isFalse();
		assertThat(ProductionHarnessMain.verifyScenarioPass(false, true, true, true, false, false, "cleaned")).isFalse();
	}

	@Test
	void cleanupRowMustBeOkWithZeroResidueAndRetainedPresent() {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("status", "ok");
		row.put("residueCount", 0);
		row.put("retainedPresent", true);
		row.put("failures", List.of());
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isTrue();
		assertThat(ProductionHarnessMain.cleanupRowOk(row, false)).isFalse();
		row.put("residueCount", 1);
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
		row.put("residueCount", 0);
		row.put("retainedPresent", false);
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
		row.put("retainedPresent", true);
		row.put("status", "fail");
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
	}

	@Test
	void cleanupRowAcceptsDecimalStringResidueZeroAndRejectsNonZeroOrInvalid() {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("status", "ok");
		row.put("residueCount", "0");
		row.put("retainedPresent", true);
		row.put("failures", List.of());
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isTrue();
		row.put("residueCount", "3");
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
		row.put("residueCount", "");
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
		row.put("residueCount", "not-a-number");
		assertThat(ProductionHarnessMain.cleanupRowOk(row, true)).isFalse();
	}

	@Test
	void keepOrCleanupDryRunCannotFormFinalPass() {
		assertThat(ProductionHarnessMain.verifyScenarioPass(true, true, true, false, true, true, "measured")).isFalse();
	}

}
