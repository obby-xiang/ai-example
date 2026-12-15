package com.example.configmgr.perf.production;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.example.configmgr.perf.redis.GateEvaluator;
import com.example.configmgr.perf.redis.Manifest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 批次 1 自证：先固定旧 provenance 与 GateEvaluator 的证据缺口，再由实现转绿。 */
class ProductionBatch1GapTest {

	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

	@Test
	void provenanceResolvesNestedAndMultiTopLevelClassesWithoutUnavailable() {
		Manifest manifest = Manifest.empty("batch1-provenance-gap", 1L, 101L, "smoke");
		manifest.add(new Manifest.Dataset("startup_topology_contract", 0, "s-topology"));
		manifest.add(new Manifest.Dataset("task_delete_slow_redis_lock_hold", 0, "s-task-delete"));
		manifest.add(new Manifest.Dataset("job_watchdog_singleflight", 0, "s-watchdog"));

		Map<String, Object> provenance = ProductionProvenance.capture(manifest);
		List<Map<String, Object>> harness = rows(provenance.get("harnessClasses"));
		assertThat(harness).isNotEmpty();
		for (Map<String, Object> row : harness) {
			assertThat(String.valueOf(row.get("classSha256"))).as("classSha for " + row.get("class"))
					.matches(SHA256);
			assertThat(String.valueOf(row.get("sourceSha256"))).as("sourceSha for " + row.get("source"))
					.matches(SHA256);
			assertThat(String.valueOf(row.get("source"))).endsWith(".java");
		}
	}

	@Test
	void provenanceCapturesAllActualLuaScriptsNotJustLegacyTen() {
		Manifest manifest = Manifest.empty("batch1-lua-gap", 1L, 101L, "smoke");
		manifest.add(new Manifest.Dataset("conversation_event_snapshot_terminal", 0, "s-conv"));
		Map<String, Object> provenance = ProductionProvenance.capture(manifest);
		List<Map<String, Object>> scripts = rows(provenance.get("luaScripts"));
		assertThat(scripts.size()).as("actual Lua scripts declared by loaded production classes").isGreaterThan(10);
		assertThat(scriptFields(scripts)).contains("ConversationFactStore.CREATE_SCRIPT",
				"ConversationFactStore.APPEND_SCRIPT", "TerminalCommit.ATTEMPT_SCRIPT", "TerminalCommit.RECEIPT_SCRIPT",
				"LeaseService.ACQUIRE_SCRIPT", "LeaseService.RENEW_SCRIPT");
		for (Map<String, Object> row : scripts) {
			assertThat(String.valueOf(row.get("sha256"))).as("lua sha for " + row.get("class") + "." + row.get("field"))
					.matches(SHA256);
		}
	}

	@Test
	void gateWithoutConfiguredThresholdIsNotSilentlyTreatedAsPass() {
		Map<String, GateEvaluator.Outcome> outcomes = new LinkedHashMap<>();
		outcomes.put("startup_runner_active_scan_1m",
				new GateEvaluator.Outcome("startup_runner_active_scan_1m", "ok", 9_999_999L, 10L, 0L));
		GateEvaluator.Decision decision = GateEvaluator.evaluate(GateEvaluator.Thresholds.defaults(), outcomes,
				List.of("startup_runner_active_scan_1m"));
		assertThat(decision.passed()).as("missing threshold must not fall back to Long.MAX_VALUE").isFalse();
		assertThat(decision.unknowns()).isNotEmpty();
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> rows(Object value) {
		return (List<Map<String, Object>>) value;
	}

	private static List<String> scriptFields(List<Map<String, Object>> rows) {
		return rows.stream().map(row -> simpleName(String.valueOf(row.get("class"))) + "." + row.get("field")).toList();
	}

	private static String simpleName(String binaryName) {
		int dot = binaryName.lastIndexOf('.');
		return dot >= 0 ? binaryName.substring(dot + 1) : binaryName;
	}

}
