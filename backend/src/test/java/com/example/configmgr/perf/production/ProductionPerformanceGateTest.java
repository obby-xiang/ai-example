package com.example.configmgr.perf.production;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionPerformanceGateTest {

	private static final String HEALTH = "health_degradation_observability";

	private static final String MEMORY_SCAN = "memory_find_ids_scan";

	private final List<String> configuredProperties = new ArrayList<>();

	@AfterEach
	void clearConfiguredProperties() {
		for (String key : this.configuredProperties) {
			System.clearProperty(key);
		}
		this.configuredProperties.clear();
	}

	@Test
	void policiesCoverEveryProductionScenarioWithExplicitThresholdAndSampleRequirement() {
		assertThat(ProductionPerformanceGate.policies()).hasSize(ProductionScenarioCatalog.selected(null).size());
		assertThat(ProductionPerformanceGate.policies().keySet())
				.containsExactlyInAnyOrderElementsOf(ProductionScenarioCatalog.selected(null).stream()
						.map(ProductionScenario::id)
						.toList());
		for (Map.Entry<String, ProductionPerformanceGate.Policy> entry : ProductionPerformanceGate.policies()
				.entrySet()) {
			ProductionPerformanceGate.Policy policy = entry.getValue();
			if ("startup_topology_contract".equals(entry.getKey())) {
				assertThat(policy.applicable()).isFalse();
				assertThat(policy.metricStatus()).isEqualTo(ProductionPerformanceGate.NOT_APPLICABLE);
				assertThat(policy.minSamples()).isZero();
				assertThat(policy.maxP95Ms()).isZero();
			}
			else {
				assertThat(policy.applicable()).as(entry.getKey()).isTrue();
				assertThat(policy.metricStatus()).isEqualTo(ProductionPerformanceGate.MEASURED);
			}
		}
	}

	@Test
	void policiesWithoutExplicitConfigurationExposeNoDefaultThresholds() {
		for (Map.Entry<String, ProductionPerformanceGate.Policy> entry : ProductionPerformanceGate.policies()
				.entrySet()) {
			if ("startup_topology_contract".equals(entry.getKey())) {
				continue;
			}
			assertThat(entry.getValue().minSamples()).as(entry.getKey()).isZero();
			assertThat(entry.getValue().maxP95Ms()).as(entry.getKey()).isZero();
		}
	}

	@Test
	void policiesReadExplicitThresholdsFromConfiguration() {
		for (String scenario : measuredScenarios()) {
			configure(scenario, "7", "777");
		}
		for (Map.Entry<String, ProductionPerformanceGate.Policy> entry : ProductionPerformanceGate.policies()
				.entrySet()) {
			if ("startup_topology_contract".equals(entry.getKey())) {
				continue;
			}
			assertThat(entry.getValue().minSamples()).as(entry.getKey()).isEqualTo(7);
			assertThat(entry.getValue().maxP95Ms()).as(entry.getKey()).isEqualTo(777L);
		}
	}

	@Test
	void allMeasuredRedisScenariosPassWithExplicitThresholdsAndZeroCommandScenarioIsNotApplicable() {
		List<String> selected = new ArrayList<>(ProductionPerformanceGate.policies().keySet());
		Map<String, String> statuses = new LinkedHashMap<>();
		CommandObservation observation = new CommandObservation(null);
		for (String scenario : selected) {
			statuses.put(scenario, "ok");
			if (!ProductionPerformanceGate.ZERO_COMMAND_SCENARIO.equals(scenario)) {
				configure(scenario, "1", "5000");
				observation.recordSuccess(
						new CommandObservation.StageContext(scenario, "measure", "scenario_total"), "GET", 500_000L);
			}
		}
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(selected,
				observation.snapshotData(), statuses);
		assertThat(decision.passed()).as(decision.failures() + " / " + decision.unknowns()).isTrue();
		assertThat(decision.scenarios()).filteredOn(row -> "startup_topology_contract".equals(row.scenario()))
				.singleElement()
				.satisfies(row -> assertThat(row.metricStatus()).isEqualTo(ProductionPerformanceGate.NOT_APPLICABLE));
	}

	@Test
	void missingThresholdsAreUnknownAndDoNotPass() {
		CommandObservation observation = observationWithSingleSample(HEALTH, 500_000L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("PERF_MAX_P95_MS_HEALTH_DEGRADATION_OBSERVABILITY"));
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("PERF_MIN_SAMPLES_HEALTH_DEGRADATION_OBSERVABILITY"));
	}

	@Test
	void partiallyMissingThresholdsAreUnknownAndDoNotPass() {
		configureProperty("PERF_MAX_P95_MS_HEALTH_DEGRADATION_OBSERVABILITY", "1000");
		CommandObservation observation = observationWithSingleSample(HEALTH, 500_000L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("PERF_MIN_SAMPLES_HEALTH_DEGRADATION_OBSERVABILITY"));
	}

	@Test
	void invalidThresholdsAreUnknownAndDoNotPass() {
		String[][] invalidCases = { { "0", "1000" }, { "-1", "1000" }, { "abc", "1000" }, { "", "1000" },
				{ "1", "0" }, { "1", "-5" }, { "1", "abc" }, { "1", "" }, { "1.5", "1000" }, { "1", "1.5" },
				{ "1", "999999999999999999999999999" } };
		for (String[] invalid : invalidCases) {
			configure(HEALTH, invalid[0], invalid[1]);
			CommandObservation observation = observationWithSingleSample(HEALTH, 500_000L);
			ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH),
					observation.snapshotData(), Map.of(HEALTH, "ok"));
			assertThat(decision.passed()).as("min=" + invalid[0] + " max=" + invalid[1]).isFalse();
			assertThat(decision.unknowns()).as("min=" + invalid[0] + " max=" + invalid[1]).isNotEmpty();
		}
	}

	@Test
	void insufficientSamplesAreUnknownAndDoNotPass() {
		configure(HEALTH, "3", "1000");
		CommandObservation observation = observationWithSingleSample(HEALTH, 500_000L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("samples=1") && text.contains("minSamples=3"));
	}

	@Test
	void missingSampleAndHighP95FailDecision() {
		configure(HEALTH, "2", "1000");
		configure(MEMORY_SCAN, "2", "1000");
		Map<String, String> statuses = Map.of(HEALTH, "ok", MEMORY_SCAN, "ok");
		CommandObservation observation = observationWithSingleSample(HEALTH, 6_000_000_000L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH, MEMORY_SCAN),
				observation.snapshotData(), statuses);
		assertThat(decision.passed()).isFalse();
		assertThat(decision.failures()).anyMatch(text -> text.contains("p95=" + 6000L));
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("samples=0") && text.contains("minSamples=2"));
	}

	@Test
	void unconfiguredScenarioHasNoThresholdDefaultAndFails() {
		CommandObservation observation = new CommandObservation(null);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of("unknown_scenario"),
				observation.snapshotData(), Map.of("unknown_scenario", "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.unknowns()).anyMatch(text -> text.contains("no explicit metric policy"));
	}

	@Test
	void notApplicableScenarioWithSamplesFails() {
		CommandObservation observation = observationWithSingleSample(ProductionPerformanceGate.ZERO_COMMAND_SCENARIO,
				100L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(
				List.of(ProductionPerformanceGate.ZERO_COMMAND_SCENARIO), observation.snapshotData(),
				Map.of(ProductionPerformanceGate.ZERO_COMMAND_SCENARIO, "ok"));
		assertThat(decision.passed()).isFalse();
	}

	@Test
	void nullScenarioStatusFails() {
		configure(HEALTH, "1", "5000");
		CommandObservation observation = observationWithSingleSample(HEALTH, 500_000L);
		ProductionPerformanceGate.Decision missingStatus = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of());
		assertThat(missingStatus.passed()).isFalse();
		assertThat(missingStatus.failures()).anyMatch(text -> text.contains("status"));

		Map<String, String> explicitNull = new LinkedHashMap<>();
		explicitNull.put(HEALTH, null);
		ProductionPerformanceGate.Decision nullStatus = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), explicitNull);
		assertThat(nullStatus.passed()).isFalse();
		assertThat(nullStatus.failures()).anyMatch(text -> text.contains("status"));

		ProductionPerformanceGate.Decision okStatus = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of(HEALTH, "ok"));
		assertThat(okStatus.passed()).isTrue();
	}

	@Test
	void zeroFiredPlannedFaultFailsDecision() {
		configure(HEALTH, "1", "5000");
		CommandObservation.ObservationSnapshot snapshot = syntheticSnapshot(List.of("fault_injection:get:k"), 1L, 0L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH), snapshot,
				Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.failures()).anyMatch(text -> text.contains("expectedFaultsPlanned=1")
				&& text.contains("expectedFaultsFired=0"));
		assertThat(decision.failures()).anyMatch(text -> text.contains("not fired"));
	}

	@Test
	void unfiredFaultsFailDecisionEvenWhenPlannedMatchesFired() {
		configure(HEALTH, "1", "5000");
		CommandObservation.ObservationSnapshot snapshot = syntheticSnapshot(List.of("stale-fault"), 1L, 1L);
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH), snapshot,
				Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.failures()).anyMatch(text -> text.contains("unfired") || text.contains("not fired"));
	}

	@Test
	void commandObservationIssuesFailDecision() {
		configure(HEALTH, "1", "5000");
		CommandObservation observation = new CommandObservation(null);
		try (CommandObservation.Scope ignored = observation.scope(HEALTH, "measure")) {
			observation.recordSuccess(new CommandObservation.StageContext(HEALTH, "measure", "s"), "GET", 500_000L);
			observation.recordExpectedFault(
					new CommandObservation.ExpectedFault("unplanned", "x", "fault_injection", "get", "k"), "get",
					System.nanoTime());
		}
		ProductionPerformanceGate.Decision decision = ProductionPerformanceGate.evaluate(List.of(HEALTH),
				observation.snapshotData(), Map.of(HEALTH, "ok"));
		assertThat(decision.passed()).isFalse();
		assertThat(decision.failures()).anyMatch(text -> text.contains("commandObservation"));
	}

	private List<String> measuredScenarios() {
		return ProductionScenarioCatalog.selected(null).stream().map(ProductionScenario::id)
				.filter(id -> !ProductionPerformanceGate.ZERO_COMMAND_SCENARIO.equals(id)).toList();
	}

	private void configure(String scenario, String minSamples, String maxP95Ms) {
		configureProperty("PERF_MIN_SAMPLES_" + envName(scenario), minSamples);
		configureProperty("PERF_MAX_P95_MS_" + envName(scenario), maxP95Ms);
	}

	private void configureProperty(String key, String value) {
		if (!this.configuredProperties.contains(key)) {
			this.configuredProperties.add(key);
		}
		System.setProperty(key, value);
	}

	private static String envName(String scenario) {
		return scenario.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
	}

	private static CommandObservation observationWithSingleSample(String scenario, long nanos) {
		CommandObservation observation = new CommandObservation(null);
		observation.recordSuccess(new CommandObservation.StageContext(scenario, "measure", "s"), "GET", nanos);
		return observation;
	}

	private static CommandObservation.ObservationSnapshot syntheticSnapshot(List<String> unfired, long planned,
			long fired) {
		Map<String, Object> raw = new LinkedHashMap<>();
		Map<String, Object> sample = new LinkedHashMap<>();
		sample.put("scenario", HEALTH);
		sample.put("sampleCount", 1L);
		sample.put("minMs", 0L);
		sample.put("meanMs", 0L);
		sample.put("p50Ms", 0L);
		sample.put("p95Ms", 1L);
		sample.put("p99Ms", 1L);
		sample.put("maxMs", 1L);
		raw.put("samples", List.of(sample));
		raw.put("phaseCounts", Map.of());
		raw.put("failures", List.of());
		raw.put("issues", List.of());
		raw.put("unexpectedFailures", 0L);
		raw.put("expectedFaultsPlanned", planned);
		raw.put("expectedFaultsFired", fired);
		raw.put("unfiredFaults", unfired);
		return CommandObservation.snapshotFromMap(raw);
	}

}
