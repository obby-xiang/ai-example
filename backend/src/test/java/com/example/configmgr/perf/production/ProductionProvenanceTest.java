package com.example.configmgr.perf.production;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.example.configmgr.perf.redis.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ProductionProvenanceTest {

	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

	@Test
	void capturesNestedAndMultiTopLevelScenarioClassesWithValidSourceHashes() {
		Manifest manifest = manifest();
		Map<String, Object> provenance = ProductionProvenance.capture(manifest);
		List<Map<String, Object>> harness = rows(provenance.get("harnessClasses"));
		assertThat(harness).hasSize(3);
		for (Map<String, Object> row : harness) {
			assertThat(String.valueOf(row.get("classSha256"))).matches(SHA256);
			assertThat(String.valueOf(row.get("sourceSha256"))).matches(SHA256);
			assertThat(String.valueOf(row.get("source"))).endsWith(".java");
		}
		assertThat(harness).anySatisfy(row -> {
			assertThat(row.get("class")).isEqualTo("com.example.configmgr.perf.production.TopologyHealthScenario$StartupTopologyContract");
			assertThat(String.valueOf(row.get("source"))).endsWith("TopologyHealthScenario.java");
		});
		assertThat(harness).anySatisfy(row -> {
			assertThat(row.get("class")).isEqualTo("com.example.configmgr.perf.production.JobWatchdogSingleflightScenario");
			assertThat(String.valueOf(row.get("source"))).endsWith("JobCoordinationScenario.java");
		});
	}

	@Test
	void capturesAllScriptsFromLoadedProductionClasses() {
		Map<String, Object> provenance = ProductionProvenance.capture(manifest());
		List<Map<String, Object>> scripts = rows(provenance.get("luaScripts"));
		assertThat(scripts.size()).isGreaterThan(10);
		List<String> keys = new ArrayList<>();
		for (Map<String, Object> row : scripts) {
			String owner = String.valueOf(row.get("class"));
			keys.add(owner.substring(owner.lastIndexOf('.') + 1) + "." + row.get("field"));
			assertThat(String.valueOf(row.get("sha256"))).matches(SHA256);
		}
		assertThat(keys).contains("ConversationFactStore.CREATE_SCRIPT", "ConversationFactStore.APPEND_SCRIPT",
				"TerminalCommit.ATTEMPT_SCRIPT", "TerminalCommit.RECEIPT_SCRIPT", "LeaseService.ACQUIRE_SCRIPT",
				"LeaseService.RENEW_SCRIPT");
	}

	@Test
	void verifyPassesOnlyWhenLoadedClassesMatchFreshCompiledOutput(@TempDir Path tempDir) throws Exception {
		Manifest manifest = manifest();
		Path testRoot = classRoot("com.example.configmgr.perf.production.TopologyHealthScenario");
		Path productionRoot = classRoot("com.example.configmgr.ai.run.RunStore");
		Map<String, Object> current = ProductionProvenance.capture(manifest, testRoot, productionRoot);
		for (Map<String, Object> row : rows(current.get("harnessClasses"))) {
			assertThat(String.valueOf(row.get("classFileSha256"))).isEqualTo(String.valueOf(row.get("classSha256")));
			assertThat(row.get("loadedFromFreshClasses")).isEqualTo(true);
		}
		for (Map<String, Object> row : rows(current.get("productionClasses"))) {
			assertThat(String.valueOf(row.get("classFileSha256"))).isEqualTo(String.valueOf(row.get("classSha256")));
			assertThat(row.get("loadedFromFreshClasses")).isEqualTo(true);
		}
		Map<String, Object> verified = ProductionProvenance.verify(manifest, testRoot, productionRoot, null);
		assertThat(verified.get("ok")).as(String.valueOf(verified.get("issues"))).isEqualTo(true);
		assertThat(ProductionProvenance.verify(manifest, null, null, null).get("ok")).isEqualTo(false);

		Path empty = Files.createDirectory(tempDir.resolve("empty"));
		Map<String, Object> missing = ProductionProvenance.verify(manifest, empty, empty, null);
		assertThat(missing.get("ok")).isEqualTo(false);
		assertThat(String.valueOf(missing.get("issues"))).contains("fresh class file missing");
	}

	@Test
	void verifyDetectsRecordedProvenanceMismatch() throws Exception {
		Manifest manifest = manifest();
		Path testRoot = classRoot("com.example.configmgr.perf.production.TopologyHealthScenario");
		Path productionRoot = classRoot("com.example.configmgr.ai.run.RunStore");
		Map<String, Object> current = ProductionProvenance.capture(manifest, testRoot, productionRoot);
		Map<String, Object> tampered = new LinkedHashMap<>(current);
		List<Map<String, Object>> harness = deepCopyRows(rows(current.get("harnessClasses")));
		Map<String, Object> first = new LinkedHashMap<>(harness.get(0));
		first.put("classSha256", "0".repeat(64));
		harness.set(0, first);
		tampered.put("harnessClasses", harness);
		Map<String, Object> verified = ProductionProvenance.verify(manifest, testRoot, productionRoot, tampered);
		assertThat(verified.get("ok")).isEqualTo(false);
		assertThat(String.valueOf(verified.get("issues"))).contains("recorded class SHA differs");
	}

	@Test
	void scansAllProductionClassesAndClassifiesExecutedAndRelatedScripts() throws Exception {
		Manifest manifest = manifest();
		Path testRoot = classRoot("com.example.configmgr.perf.production.TopologyHealthScenario");
		Path productionRoot = classRoot("com.example.configmgr.ai.run.RunStore");
		Map<String, Object> provenance = ProductionProvenance.capture(manifest, testRoot, productionRoot);
		List<String> scanned = scanClassNames(productionRoot);
		assertThat(provenance.get("scannedClassCount")).isEqualTo(scanned.size());
		List<Map<String, Object>> production = rows(provenance.get("productionClasses"));
		assertThat(production).hasSize(scanned.size());
		assertThat(production.stream().map(row -> String.valueOf(row.get("class"))).toList())
				.containsExactlyInAnyOrderElementsOf(scanned);
		for (Map<String, Object> row : production) {
			assertThat(String.valueOf(row.get("classSha256"))).as("classSha " + row.get("class")).matches(SHA256);
			assertThat(String.valueOf(row.get("sourceSha256"))).as("sourceSha " + row.get("class")).matches(SHA256);
			assertThat(String.valueOf(row.get("source"))).endsWith(".java");
		}
		assertThat(scanned).contains("org.springframework.ai.openai.ReasoningAwareOpenAiChatModel",
				"org.springframework.ai.openai.api.ResponseBoundOpenAiApi");
		assertThat(production).anySatisfy(row -> {
			assertThat(row.get("class")).isEqualTo("org.springframework.ai.openai.ReasoningAwareOpenAiChatModel");
			assertThat(String.valueOf(row.get("source"))).endsWith("ReasoningAwareOpenAiChatModel.java");
			assertThat(String.valueOf(row.get("sourceSha256"))).matches(SHA256);
		});

		List<Map<String, Object>> scripts = rows(provenance.get("luaScripts"));
		List<String> scriptKeys = scriptFields(scripts);
		assertThat(scripts).hasSize(expectedScriptFields(productionRoot).size());
		assertThat(scriptKeys).containsAll(expectedScriptFields(productionRoot));
		List<String> auditScripts = List.of("ConversationPurgeGuard.ACQUIRE", "ConversationPurgeGuard.FINISH",
				"ExportJobInputStore.FREEZE_SCRIPT", "ExportFilterDraftStore.WRITE_SCRIPT",
				"ExportFilterDraftStore.CONFIRM_SCRIPT", "AiConfigIdGenerator.NEXT_ID_SCRIPT",
				"ClientRequestRegistry.CLAIM_SCRIPT", "ClientRequestRegistry.CANCEL_SCRIPT",
				"ClientRequestRegistry.COMPLETE_SCRIPT", "ClientRequestRegistry.RELEASE_SCRIPT");
		assertThat(scriptKeys).containsAll(auditScripts);
		assertThat(scripts).filteredOn(row -> auditScripts
				.contains(simpleName(String.valueOf(row.get("class"))) + "." + row.get("field")))
				.hasSize(auditScripts.size())
				.allSatisfy(row -> assertThat(row.get("execution")).isEqualTo("related"));
		assertThat(scripts).anySatisfy(row -> {
			assertThat(simpleName(String.valueOf(row.get("class"))) + "." + row.get("field"))
					.isEqualTo("LeaseService.ACQUIRE_SCRIPT");
			assertThat(row.get("execution")).isEqualTo("directBoundary");
		});

		List<Map<String, Object>> boundary = rows(provenance.get("boundaryClasses"));
		assertThat(boundary).anySatisfy(row -> {
			assertThat(row.get("class")).isEqualTo("com.example.configmgr.ai.run.LeaseService");
			assertThat(row.get("execution")).isEqualTo("directBoundary");
		});
		assertThat(boundary).anySatisfy(row -> {
			assertThat(row.get("class")).isEqualTo("com.example.configmgr.ai.config.AiConfigIdGenerator");
			assertThat(row.get("execution")).isEqualTo("related");
		});
		assertThat(boundary).filteredOn(row -> List
				.of("com.example.configmgr.ai.fact.ConversationPurgeGuard",
						"com.example.configmgr.export.filter.ExportJobInputStore",
						"com.example.configmgr.export.filter.ExportFilterDraftStore",
						"com.example.configmgr.ai.config.AiConfigIdGenerator",
						"com.example.configmgr.ai.run.ClientRequestRegistry")
				.contains(String.valueOf(row.get("class"))))
				.hasSize(5)
				.allSatisfy(row -> assertThat(row.get("execution")).isEqualTo("related"));
		@SuppressWarnings("unchecked")
		Map<String, Object> counts = (Map<String, Object>) provenance.get("counts");
		assertThat(counts.get("scannedClasses")).isEqualTo(scanned.size());
		assertThat(counts.get("luaScripts")).isEqualTo(scripts.size());
		assertThat((Integer) counts.get("directBoundaryLuaScripts")).isPositive();
		assertThat((Integer) counts.get("relatedLuaScripts")).isPositive();
	}

	@Test
	void verifyDetectsProductionClassAndScriptCountDrift() throws Exception {
		Manifest manifest = manifest();
		Path testRoot = classRoot("com.example.configmgr.perf.production.TopologyHealthScenario");
		Path productionRoot = classRoot("com.example.configmgr.ai.run.RunStore");
		Map<String, Object> current = ProductionProvenance.capture(manifest, testRoot, productionRoot);

		Map<String, Object> missingClass = new LinkedHashMap<>(current);
		List<Map<String, Object>> production = deepCopyRows(rows(current.get("productionClasses")));
		production.remove(0);
		missingClass.put("productionClasses", production);
		Map<String, Object> missingClassVerified = ProductionProvenance.verify(manifest, testRoot, productionRoot,
				missingClass);
		assertThat(missingClassVerified.get("ok")).isEqualTo(false);
		assertThat(String.valueOf(missingClassVerified.get("issues"))).contains("productionClasses");

		Map<String, Object> badCounts = new LinkedHashMap<>(current);
		@SuppressWarnings("unchecked")
		Map<String, Object> counts = new LinkedHashMap<>((Map<String, Object>) current.get("counts"));
		counts.put("scannedClasses", 0);
		badCounts.put("counts", counts);
		Map<String, Object> countVerified = ProductionProvenance.verify(manifest, testRoot, productionRoot, badCounts);
		assertThat(countVerified.get("ok")).isEqualTo(false);
		assertThat(String.valueOf(countVerified.get("issues"))).contains("counts");
	}

	private static List<String> scanClassNames(Path classesRoot) throws Exception {
		try (var files = Files.walk(classesRoot)) {
			return files.filter(path -> path.toString().endsWith(".class"))
					.map(path -> classesRoot.relativize(path).toString().replace('\\', '/'))
					.map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
					.filter(name -> !name.equals("module-info") && !name.startsWith("META-INF."))
					.sorted()
					.toList();
		}
	}

	private static List<String> expectedScriptFields(Path classesRoot) throws Exception {
		ClassLoader loader = Thread.currentThread().getContextClassLoader();
		List<String> keys = new ArrayList<>();
		for (String binaryName : scanClassNames(classesRoot)) {
			Class<?> type = Class.forName(binaryName, false, loader);
			for (java.lang.reflect.Field field : type.getDeclaredFields()) {
				if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()
						&& org.springframework.data.redis.core.script.RedisScript.class
								.isAssignableFrom(field.getType())) {
					keys.add(simpleName(binaryName) + "." + field.getName());
				}
			}
		}
		return keys;
	}

	private static String simpleName(String binaryName) {
		int dot = binaryName.lastIndexOf('.');
		return dot >= 0 ? binaryName.substring(dot + 1) : binaryName;
	}

	private static List<String> scriptFields(List<Map<String, Object>> rows) {
		return rows.stream().map(row -> simpleName(String.valueOf(row.get("class"))) + "." + row.get("field")).toList();
	}

	private static Path classRoot(String binaryName) throws Exception {
		Class<?> type = Class.forName(binaryName);
		return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
	}

	private static Manifest manifest() {
		Manifest manifest = Manifest.empty("provenance-test", 1L, 101L, "smoke");
		manifest.add(new Manifest.Dataset("startup_topology_contract", 0, "s-topology"));
		manifest.add(new Manifest.Dataset("task_delete_slow_redis_lock_hold", 0, "s-delete"));
		manifest.add(new Manifest.Dataset("job_watchdog_singleflight", 0, "s-watchdog"));
		return manifest;
	}

	private static void copyLoadedClasses(Path targetRoot, String... binaryNames) throws Exception {
		ClassLoader loader = ProductionProvenanceTest.class.getClassLoader();
		for (String binaryName : binaryNames) {
			String resource = binaryName.replace('.', '/') + ".class";
			URL url = loader.getResource(resource);
			assertThat(url).as("class resource " + resource).isNotNull();
			Path destination = targetRoot.resolve(resource);
			Files.createDirectories(destination.getParent());
			try (var input = url.openStream()) {
				Files.copy(input, destination);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> rows(Object value) {
		return (List<Map<String, Object>>) value;
	}

	private static List<Map<String, Object>> deepCopyRows(List<Map<String, Object>> rows) {
		List<Map<String, Object>> copy = new ArrayList<>();
		for (Map<String, Object> row : rows) {
			copy.add(new LinkedHashMap<>(row));
		}
		return copy;
	}

}
