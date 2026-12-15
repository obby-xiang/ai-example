package com.example.configmgr.perf.production;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** Explicit per-scenario performance policy for the 23 production scenarios; thresholds must come from configuration. */
final class ProductionPerformanceGate {

	static final String NOT_APPLICABLE = "NOT_APPLICABLE";

	static final String MEASURED = "MEASURED";

	record Policy(String scenario, boolean applicable, String metricStatus, int minSamples, long maxP95Ms) {
	}

	record ScenarioResult(String scenario, String metricStatus, long sampleCount, long p95Ms, int minSamples,
			long maxP95Ms, String scenarioStatus, boolean passed, List<String> failures) {

		Map<String, Object> toMap() {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("scenario", this.scenario);
			row.put("metricStatus", this.metricStatus);
			row.put("sampleCount", this.sampleCount);
			row.put("p95Ms", this.p95Ms);
			row.put("minSamples", this.minSamples);
			row.put("maxP95Ms", this.maxP95Ms);
			row.put("scenarioStatus", this.scenarioStatus);
			row.put("passed", this.passed);
			row.put("failures", this.failures);
			return row;
		}
	}

	record Decision(boolean passed, List<String> failures, List<String> unknowns, List<ScenarioResult> scenarios,
			long unexpectedFailures, long expectedFaultsPlanned, long expectedFaultsFired) {

		Map<String, Object> toMap() {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("passed", this.passed);
			out.put("failures", this.failures);
			out.put("unknowns", this.unknowns);
			List<Map<String, Object>> rows = new ArrayList<>();
			for (ScenarioResult scenario : this.scenarios) {
				rows.add(scenario.toMap());
			}
			out.put("scenarios", rows);
			out.put("unexpectedFailures", this.unexpectedFailures);
			out.put("expectedFaultsPlanned", this.expectedFaultsPlanned);
			out.put("expectedFaultsFired", this.expectedFaultsFired);
			return out;
		}
	}

	private static final List<String> REAL_REDIS_SCENARIOS = List.of(
			"startup_runner_active_scan_1m",
			"run_hitl_decision_claim_complete",
			"memory_concurrent_cas_and_staging",
			"kb_generation_prune_recovery",
			"lease_fenced_takeover_cluster",
			"conversation_event_snapshot_terminal",
			"conversation_recovery_decision_terminal",
			"job_watchdog_singleflight",
			"task_delete_slow_redis_lock_hold",
			"task_event_pubsub_fanout",
			"task_event_slow_emitter_saturation",
			"transcript_large_pagination",
			"kb_refresh_large_corpus",
			"redis_availability_down_recovery",
			"fact_summary_compaction_lease_cas",
			"task_event_redis_down_lazy_start",
			"cancel_and_observation_lifecycle",
			"memory_find_ids_scan",
			"kb_cache_outage_fallback",
			"ai_model_catalog_cache",
			"create_task_draft_merge_large",
			"health_degradation_observability");

	static final String ZERO_COMMAND_SCENARIO = "startup_topology_contract";

	static final String MAX_P95_ENV_PREFIX = "PERF_MAX_P95_MS_";

	static final String MIN_SAMPLES_ENV_PREFIX = "PERF_MIN_SAMPLES_";

	private ProductionPerformanceGate() {
	}

	static Map<String, Policy> policies() {
		return policies(ProductionPerformanceGate::configuredValue);
	}

	static Map<String, Policy> policies(Map<String, String> config) {
		return policies(key -> config == null ? null : config.get(key));
	}

	private static Map<String, Policy> policies(Function<String, String> lookup) {
		Map<String, Policy> policies = new LinkedHashMap<>();
		for (String scenario : REAL_REDIS_SCENARIOS) {
			Thresholds thresholds = resolveThresholds(scenario, lookup);
			policies.put(scenario, new Policy(scenario, true, MEASURED, thresholds.minSamples(),
					thresholds.maxP95Ms()));
		}
		policies.put(ZERO_COMMAND_SCENARIO, new Policy(ZERO_COMMAND_SCENARIO, false, NOT_APPLICABLE, 0, 0L));
		return Map.copyOf(policies);
	}

	static Decision evaluate(List<String> selectedScenarios, CommandObservation.ObservationSnapshot snapshot,
			Map<String, String> scenarioStatuses) {
		return evaluate(selectedScenarios, snapshot, scenarioStatuses, ProductionPerformanceGate::configuredValue);
	}

	static Decision evaluate(List<String> selectedScenarios, CommandObservation.ObservationSnapshot snapshot,
			Map<String, String> scenarioStatuses, Map<String, String> config) {
		return evaluate(selectedScenarios, snapshot, scenarioStatuses,
				key -> config == null ? null : config.get(key));
	}

	private static Decision evaluate(List<String> selectedScenarios, CommandObservation.ObservationSnapshot snapshot,
			Map<String, String> scenarioStatuses, Function<String, String> lookup) {
		List<String> failures = new ArrayList<>();
		List<String> unknowns = new ArrayList<>();
		List<ScenarioResult> results = new ArrayList<>();
		for (String scenario : selectedScenarios) {
			CommandObservation.ScenarioSamples samples = snapshot.sample(scenario);
			long sampleCount = samples == null ? 0L : samples.sampleCount();
			long p95Ms = samples == null ? 0L : samples.p95Ms();
			String scenarioStatus = scenarioStatuses.get(scenario);
			List<String> scenarioFailures = new ArrayList<>();
			List<String> scenarioUnknowns = new ArrayList<>();
			if (ZERO_COMMAND_SCENARIO.equals(scenario)) {
				if (sampleCount != 0L) {
					scenarioFailures.add(scenario + ": metricStatus=" + NOT_APPLICABLE
							+ " must not have Redis command samples, got " + sampleCount);
				}
				checkScenarioStatus(scenario, scenarioStatus, scenarioFailures);
				failures.addAll(scenarioFailures);
				results.add(new ScenarioResult(scenario, NOT_APPLICABLE, sampleCount, p95Ms, 0, 0L, scenarioStatus,
						scenarioFailures.isEmpty(), List.copyOf(scenarioFailures)));
				continue;
			}
			if (!REAL_REDIS_SCENARIOS.contains(scenario)) {
				String unknown = scenario + ": no explicit metric policy/threshold configured";
				unknowns.add(unknown);
				results.add(new ScenarioResult(scenario, "UNCONFIGURED", 0L, 0L, 0, 0L, scenarioStatus, false,
						List.of(unknown)));
				continue;
			}
			Thresholds thresholds = resolveThresholds(scenario, lookup);
			if (!thresholds.configured()) {
				scenarioUnknowns.addAll(thresholds.issues());
			}
			else {
				if (sampleCount < thresholds.minSamples()) {
					scenarioUnknowns.add(scenario + ": samples=" + sampleCount + " < minSamples="
							+ thresholds.minSamples());
				}
				if (p95Ms > thresholds.maxP95Ms()) {
					scenarioFailures.add(scenario + ": p95=" + p95Ms + "ms > " + thresholds.maxP95Ms() + "ms");
				}
			}
			checkScenarioStatus(scenario, scenarioStatus, scenarioFailures);
			unknowns.addAll(scenarioUnknowns);
			failures.addAll(scenarioFailures);
			List<String> rowReasons = new ArrayList<>(scenarioFailures);
			rowReasons.addAll(scenarioUnknowns);
			results.add(new ScenarioResult(scenario, MEASURED, sampleCount, p95Ms, thresholds.minSamples(),
					thresholds.maxP95Ms(), scenarioStatus, scenarioFailures.isEmpty() && scenarioUnknowns.isEmpty(),
					List.copyOf(rowReasons)));
		}
		for (String issue : snapshot.issues()) {
			failures.add("commandObservation: " + issue);
		}
		long planned = snapshot.expectedFaultsPlanned();
		long fired = snapshot.expectedFaultsFired();
		if (planned != fired) {
			failures.add("planned faults mismatch: expectedFaultsPlanned=" + planned + " expectedFaultsFired=" + fired);
		}
		if (!snapshot.unfiredFaults().isEmpty()) {
			failures.add("expected faults not fired (unfired)=" + snapshot.unfiredFaults());
		}
		return new Decision(failures.isEmpty() && unknowns.isEmpty(), List.copyOf(failures), List.copyOf(unknowns),
				List.copyOf(results), snapshot.unexpectedFailures(), planned, fired);
	}

	private static void checkScenarioStatus(String scenario, String scenarioStatus, List<String> failures) {
		if (scenarioStatus == null) {
			failures.add(scenario + ": scenario status missing (null)");
		}
		else if (!"ok".equals(scenarioStatus)) {
			failures.add(scenario + ": scenario status=" + scenarioStatus);
		}
	}

	private record Thresholds(boolean configured, int minSamples, long maxP95Ms, List<String> issues) {
	}

	private static Thresholds resolveThresholds(String scenario, Function<String, String> lookup) {
		List<String> issues = new ArrayList<>();
		int minSamples = parsePositiveInt(minSamplesEnvVar(scenario), lookup.apply(minSamplesEnvVar(scenario)),
				issues);
		long maxP95Ms = parsePositiveLong(maxP95EnvVar(scenario), lookup.apply(maxP95EnvVar(scenario)), issues);
		if (!issues.isEmpty()) {
			return new Thresholds(false, 0, 0L, List.copyOf(issues));
		}
		return new Thresholds(true, minSamples, maxP95Ms, List.of());
	}

	static String minSamplesEnvVar(String scenario) {
		return MIN_SAMPLES_ENV_PREFIX + envSuffix(scenario);
	}

	static String maxP95EnvVar(String scenario) {
		return MAX_P95_ENV_PREFIX + envSuffix(scenario);
	}

	private static String envSuffix(String scenario) {
		return scenario.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
	}

	private static int parsePositiveInt(String key, String raw, List<String> issues) {
		if (raw == null || raw.isBlank()) {
			issues.add(key + " is required (must be a positive integer)");
			return 0;
		}
		try {
			int value = Integer.parseInt(raw.trim());
			if (value <= 0) {
				issues.add(key + " must be positive (got '" + raw + "')");
				return 0;
			}
			return value;
		}
		catch (NumberFormatException ex) {
			issues.add(key + " must be a positive integer (got '" + raw + "')");
			return 0;
		}
	}

	private static long parsePositiveLong(String key, String raw, List<String> issues) {
		if (raw == null || raw.isBlank()) {
			issues.add(key + " is required (must be a positive integer)");
			return 0L;
		}
		try {
			long value = Long.parseLong(raw.trim());
			if (value <= 0L) {
				issues.add(key + " must be positive (got '" + raw + "')");
				return 0L;
			}
			return value;
		}
		catch (NumberFormatException ex) {
			issues.add(key + " must be a positive integer (got '" + raw + "')");
			return 0L;
		}
	}

	private static String configuredValue(String key) {
		String property = System.getProperty(key);
		return property != null ? property : System.getenv(key);
	}

}
