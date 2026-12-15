package com.example.configmgr.perf.production;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.example.configmgr.ai.config.AiModelCatalog;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.context.CompactionPlanner;
import com.example.configmgr.ai.context.ContextSummaryClient;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.kb.CachedKbSource;
import com.example.configmgr.ai.kb.KbCache;
import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.kb.LocalDirKbSource;
import com.example.configmgr.ai.kb.RedisKbCacheStore;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TerminalCommit;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.config.RedisClusterTopologyGuard;
import com.example.configmgr.health.HealthController;
import com.example.configmgr.health.ReadinessProbeRunner;
import com.example.configmgr.health.ReadinessService;
import com.example.configmgr.job.service.JobCancellationRegistry;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.example.configmgr.job.service.JobWatchdog;
import com.example.configmgr.job.service.RunnerActiveKeyCleanupRunner;
import com.example.configmgr.job.service.StaleJobRecoveryRunner;
import com.example.configmgr.perf.redis.Manifest;
import com.example.configmgr.task.service.RedisTaskEventBus;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Evidence for the classes, sources and Lua scripts actually present in the freshly compiled output.
 * Nested binary names are resolved by their '/'-separated class resource and multi-top-level sources by declaration.
 */
final class ProductionProvenance {

	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

	private static final Pattern SOURCE_DECLARATION = Pattern.compile(
			"(?m)^(?:public\\s+)?(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\b");

	private static final List<Class<?>> DIRECT_BOUNDARY_CLASSES = List.of(
			AiModelCatalog.class, RedisAvailability.class, CompactionPlanner.class, ContextSummaryClient.class,
			ConversationFactStore.class, ConversationSnapshotProjector.class, ConversationTranscriptStore.class,
			CachedKbSource.class, KbCache.class, KbService.class, LocalDirKbSource.class, RedisKbCacheStore.class,
			RedisChatMemoryRepository.class, SettlementObservationStore.class,
			CancellationRegistry.class, ClaimCoordinator.class, CreateTaskDraftStore.class, LeaseService.class,
			RedisConversationEventStore.class, RunStore.class, SessionDueIndex.class, TerminalCommit.class,
			RedisClusterTopologyGuard.class, HealthController.class, ReadinessProbeRunner.class,
			ReadinessService.class, JobCancellationRegistry.class, JobHeartbeatRegistry.class, JobWatchdog.class,
			RunnerActiveKeyCleanupRunner.class, StaleJobRecoveryRunner.class, RedisTaskEventBus.class,
			TaskService.class, TaskSseService.class);

	private static final Set<String> DIRECT_BOUNDARY_NAMES = boundaryNames();

	private static final String DIRECT_BOUNDARY = "directBoundary";

	private static final String RELATED = "related";

	private static final Map<String, Path> SOURCE_INDEX = new ConcurrentHashMap<>();

	private ProductionProvenance() {
	}

	private static Set<String> boundaryNames() {
		Set<String> names = new LinkedHashSet<>();
		for (Class<?> type : DIRECT_BOUNDARY_CLASSES) {
			names.add(type.getName());
		}
		return Set.copyOf(names);
	}

	static Path configuredClassesDir() {
		String raw = System.getenv("PERF_CLASSES_DIR");
		if (raw == null || raw.isBlank()) {
			raw = System.getProperty("perf.classes.dir");
		}
		return raw == null || raw.isBlank() ? null : Path.of(raw).toAbsolutePath().normalize();
	}

	static Path configuredTestClassesDir() {
		String raw = System.getenv("PERF_TEST_CLASSES_DIR");
		if (raw == null || raw.isBlank()) {
			raw = System.getProperty("perf.test.classes.dir");
		}
		return raw == null || raw.isBlank() ? null : Path.of(raw).toAbsolutePath().normalize();
	}

	static Map<String, Object> capture(Manifest manifest) {
		return capture(manifest, configuredTestClassesDir(), configuredClassesDir());
	}

	static Map<String, Object> capture(Manifest manifest, Path freshClassesDir) {
		return capture(manifest, freshClassesDir, freshClassesDir);
	}

	static Map<String, Object> capture(Manifest manifest, Path freshTestClassesDir, Path freshClassesDir) {
		Map<String, Object> out = new LinkedHashMap<>();
		Path repoRoot = repoRoot();
		Path testClassesDir = freshTestClassesDir == null ? null : freshTestClassesDir.toAbsolutePath().normalize();
		Path classesDir = freshClassesDir == null ? null : freshClassesDir.toAbsolutePath().normalize();
		out.put("testClassesRoot", testClassesDir == null ? "unset" : testClassesDir.toString());
		out.put("classesRoot", classesDir == null ? "unset" : classesDir.toString());
		out.put("git", gitEvidence(repoRoot));
		List<Map<String, Object>> harness = new ArrayList<>();
		for (String scenario : new TreeSet<>(manifest.datasets.stream().map(dataset -> dataset.scenario).toList())) {
			Class<?> type = ProductionScenarioCatalog.byId(scenario).getClass();
			Map<String, Object> row = classEvidence(type, repoRoot, testClassesDir);
			row.put("scenario", scenario);
			harness.add(row);
		}
		harness.sort(Comparator.comparing(row -> String.valueOf(row.get("class"))));
		out.put("harnessClasses", harness);

		Path scanRoot = classesDir != null ? classesDir : classpathClassesRoot();
		List<String> scannedNames = scanClassNames(scanRoot);
		Map<String, Class<?>> loaded = loadWithoutInitialization(scannedNames);
		List<Map<String, Object>> production = new ArrayList<>();
		for (String binaryName : scannedNames) {
			production.add(classEvidence(binaryName, loaded.get(binaryName), repoRoot, classesDir));
		}
		out.put("scannedClassCount", scannedNames.size());
		out.put("productionClasses", production);

		List<Map<String, Object>> scripts = new ArrayList<>();
		Set<String> relatedOwners = new LinkedHashSet<>();
		for (String binaryName : scannedNames) {
			Class<?> type = loaded.get(binaryName);
			if (type == null) {
				continue;
			}
			for (Field field : type.getDeclaredFields()) {
				if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()
						|| !RedisScript.class.isAssignableFrom(field.getType())) {
					continue;
				}
				String execution = executionFor(binaryName);
				if (RELATED.equals(execution)) {
					relatedOwners.add(binaryName);
				}
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("class", binaryName);
				row.put("field", field.getName());
				row.put("execution", execution);
				try {
					field.setAccessible(true);
					Object value = field.get(null);
					if (value instanceof RedisScript<?> script) {
						row.put("sha256", sha256(script.getScriptAsString().getBytes(StandardCharsets.UTF_8)));
					}
					else {
						row.put("error", "not a RedisScript instance");
						row.put("sha256", "error:not-instance");
					}
				}
				catch (Exception ex) {
					row.put("error", ex.getClass().getSimpleName());
					row.put("sha256", "error:" + ex.getClass().getSimpleName());
				}
				scripts.add(row);
			}
		}
		scripts.sort(Comparator.comparing(row -> row.get("class") + "." + row.get("field")));
		out.put("luaScripts", scripts);

		List<Map<String, Object>> boundary = new ArrayList<>();
		for (String binaryName : DIRECT_BOUNDARY_NAMES) {
			Map<String, Object> row = classEvidence(binaryName, loaded.get(binaryName), repoRoot, classesDir);
			row.put("execution", DIRECT_BOUNDARY);
			boundary.add(row);
		}
		for (String binaryName : relatedOwners) {
			Map<String, Object> row = classEvidence(binaryName, loaded.get(binaryName), repoRoot, classesDir);
			row.put("execution", RELATED);
			boundary.add(row);
		}
		boundary.sort(Comparator.comparing(row -> String.valueOf(row.get("class"))));
		out.put("boundaryClasses", boundary);

		Map<String, Object> counts = new LinkedHashMap<>();
		counts.put("scannedClasses", scannedNames.size());
		counts.put("productionClasses", production.size());
		counts.put("boundaryClasses", boundary.size());
		counts.put("directBoundaryClasses", countExecution(boundary, DIRECT_BOUNDARY));
		counts.put("relatedBoundaryClasses", countExecution(boundary, RELATED));
		counts.put("luaScripts", scripts.size());
		counts.put("directBoundaryLuaScripts", countExecution(scripts, DIRECT_BOUNDARY));
		counts.put("relatedLuaScripts", countExecution(scripts, RELATED));
		out.put("counts", counts);
		return out;
	}

	private static int countExecution(List<Map<String, Object>> rows, String execution) {
		int count = 0;
		for (Map<String, Object> row : rows) {
			if (execution.equals(row.get("execution"))) {
				count++;
			}
		}
		return count;
	}

	private static String executionFor(String binaryName) {
		return DIRECT_BOUNDARY_NAMES.contains(binaryName) ? DIRECT_BOUNDARY : RELATED;
	}

	static Map<String, Object> verify(Manifest manifest, Path freshClassesDir, Map<String, Object> recorded) {
		return verify(manifest, freshClassesDir, freshClassesDir, recorded);
	}

	static Map<String, Object> verify(Manifest manifest, Path freshTestClassesDir, Path freshClassesDir,
			Map<String, Object> recorded) {
		Map<String, Object> current = capture(manifest, freshTestClassesDir, freshClassesDir);
		List<String> issues = new ArrayList<>();
		validateRoot("PERF_TEST_CLASSES_DIR", freshTestClassesDir, issues);
		validateRoot("PERF_CLASSES_DIR", freshClassesDir, issues);
		Path root = repoRoot();
		validateClassRows(current.get("harnessClasses"), "harnessClasses", freshTestClassesDir, root, issues);
		validateClassRows(current.get("productionClasses"), "productionClasses", freshClassesDir, root, issues);
		validateBoundaryClasses(current.get("boundaryClasses"), freshClassesDir, root, issues);
		validateLua(current.get("luaScripts"), issues);
		validateCounts(current, freshClassesDir, issues);
		if (recorded != null) {
			compareRecorded(recorded, current, issues);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("ok", issues.isEmpty());
		out.put("issues", List.copyOf(issues));
		out.put("testClassesRoot", current.get("testClassesRoot"));
		out.put("classesRoot", current.get("classesRoot"));
		out.put("harnessClassesChecked", sizeOf(current.get("harnessClasses")));
		out.put("productionClassesChecked", sizeOf(current.get("productionClasses")));
		out.put("boundaryClassesChecked", sizeOf(current.get("boundaryClasses")));
		out.put("luaScriptsChecked", sizeOf(current.get("luaScripts")));
		out.put("scannedClassesChecked", current.get("scannedClassCount"));
		return out;
	}

	private static void validateRoot(String label, Path dir, List<String> issues) {
		if (dir == null) {
			issues.add(label + " fresh classes output is not configured");
		}
		else if (!Files.isDirectory(dir)) {
			issues.add(label + " fresh classes dir does not exist: " + dir);
		}
	}

	@SuppressWarnings("unchecked")
	private static void validateClassRows(Object rawRows, String label, Path freshClassesDir, Path repoRoot,
			List<String> issues) {
		if (!(rawRows instanceof List<?> rows) || rows.isEmpty()) {
			issues.add(label + ": no class provenance entries");
			return;
		}
		for (Object rawRow : rows) {
			if (!(rawRow instanceof Map<?, ?> map)) {
				issues.add(label + ": malformed class entry");
				continue;
			}
			Map<String, Object> row = (Map<String, Object>) map;
			String binaryName = String.valueOf(row.get("class"));
			String classSha = String.valueOf(row.get("classSha256"));
			String source = String.valueOf(row.get("source"));
			String sourceSha = String.valueOf(row.get("sourceSha256"));
			String classFileSha = String.valueOf(row.get("classFileSha256"));
			if (!isSha(classSha)) {
				issues.add(label + " " + binaryName + ": invalid/unavailable classSha256=" + classSha);
			}
			if (!isSha(sourceSha)) {
				issues.add(label + " " + binaryName + ": invalid/unavailable sourceSha256=" + sourceSha);
			}
			if (source.endsWith("unavailable") || !source.endsWith(".java")) {
				issues.add(label + " " + binaryName + ": source mapping missing (" + source + ")");
			}
			else {
				Path sourceFile = repoRoot.resolve(source);
				String currentSourceSha = fileSha256(sourceFile);
				if (!isSha(currentSourceSha)) {
					issues.add(label + " " + binaryName + ": source file missing " + source);
				}
				else if (!currentSourceSha.equals(sourceSha)) {
					issues.add(label + " " + binaryName + ": source SHA mismatch for " + source);
				}
			}
			if (!isSha(classFileSha)) {
				issues.add(label + " " + binaryName + ": fresh compiled class file SHA unavailable (" + classFileSha + ")");
			}
			else if (!classFileSha.equals(classSha)) {
				issues.add(label + " " + binaryName + ": loaded class SHA differs from fresh compiled file SHA");
			}
			if (freshClassesDir != null) {
				Path expected = freshClassesDir.toAbsolutePath().normalize()
						.resolve(binaryName.replace('.', '/') + ".class");
				String freshSha = fileSha256(expected);
				if (!isSha(freshSha)) {
					issues.add(label + " " + binaryName + ": fresh class file missing " + expected);
				}
				else if (!freshSha.equals(classSha)) {
					issues.add(label + " " + binaryName + ": fresh class file SHA != loaded class SHA");
				}
				if (!Boolean.TRUE.equals(row.get("loadedFromFreshClasses"))) {
					issues.add(label + " " + binaryName + ": class was not loaded from fresh classes dir");
				}
			}
		}
	}

	private static void validateBoundaryClasses(Object rawRows, Path freshClassesDir, Path repoRoot,
			List<String> issues) {
		if (!(rawRows instanceof List<?> rows) || rows.isEmpty()) {
			issues.add("boundaryClasses: no class provenance entries");
			return;
		}
		validateClassRows(rawRows, "boundaryClasses", freshClassesDir, repoRoot, issues);
		for (Object rawRow : rows) {
			if (!(rawRow instanceof Map<?, ?> map)) {
				continue;
			}
			String binaryName = String.valueOf(map.get("class"));
			String execution = String.valueOf(map.get("execution"));
			String expected = executionFor(binaryName);
			if (!DIRECT_BOUNDARY.equals(execution) && !RELATED.equals(execution)) {
				issues.add("boundaryClasses " + binaryName + ": invalid execution=" + execution);
			}
			else if (!expected.equals(execution)) {
				issues.add("boundaryClasses " + binaryName + ": execution=" + execution + " expected=" + expected);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static void validateLua(Object rawScripts, List<String> issues) {
		if (!(rawScripts instanceof List<?> scripts) || scripts.isEmpty()) {
			issues.add("luaScripts: no Lua script provenance entries");
			return;
		}
		for (Object rawScript : scripts) {
			if (!(rawScript instanceof Map<?, ?> map)) {
				issues.add("luaScripts: malformed entry");
				continue;
			}
			Map<String, Object> row = (Map<String, Object>) map;
			String owner = String.valueOf(row.get("class"));
			String field = String.valueOf(row.get("field"));
			String sha = String.valueOf(row.get("sha256"));
			String execution = String.valueOf(row.get("execution"));
			if (!DIRECT_BOUNDARY.equals(execution) && !RELATED.equals(execution)) {
				issues.add("luaScripts " + owner + "." + field + ": invalid execution=" + execution);
			}
			else if (!executionFor(owner).equals(execution)) {
				issues.add("luaScripts " + owner + "." + field + ": execution=" + execution + " expected="
						+ executionFor(owner));
			}
			if (!isSha(sha)) {
				issues.add("luaScripts " + owner + "." + field + ": invalid/unavailable sha256=" + sha);
				continue;
			}
			String recomputed = scriptShaByReflection(owner, field);
			if (!isSha(recomputed)) {
				issues.add("luaScripts " + owner + "." + field + ": script field unavailable (" + recomputed + ")");
			}
			else if (!recomputed.equals(sha)) {
				issues.add("luaScripts " + owner + "." + field + ": SHA mismatch vs loaded class script");
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static void validateCounts(Map<String, Object> current, Path freshClassesDir, List<String> issues) {
		if (!(current.get("counts") instanceof Map<?, ?> map)) {
			issues.add("counts: missing provenance counts");
			return;
		}
		Map<String, Object> counts = (Map<String, Object>) map;
		int productionSize = sizeOf(current.get("productionClasses"));
		int boundarySize = sizeOf(current.get("boundaryClasses"));
		int luaSize = sizeOf(current.get("luaScripts"));
		int scanned = current.get("scannedClassCount") instanceof Number number ? number.intValue() : -1;
		checkCount(counts, "scannedClasses", scanned, issues);
		checkCount(counts, "productionClasses", productionSize, issues);
		checkCount(counts, "boundaryClasses", boundarySize, issues);
		checkCount(counts, "luaScripts", luaSize, issues);
		checkCount(counts, "directBoundaryClasses", countExecutionRows(current.get("boundaryClasses"), DIRECT_BOUNDARY),
				issues);
		checkCount(counts, "relatedBoundaryClasses", countExecutionRows(current.get("boundaryClasses"), RELATED),
				issues);
		checkCount(counts, "directBoundaryLuaScripts", countExecutionRows(current.get("luaScripts"), DIRECT_BOUNDARY),
				issues);
		checkCount(counts, "relatedLuaScripts", countExecutionRows(current.get("luaScripts"), RELATED), issues);
		if (scanned != productionSize) {
			issues.add("counts: scannedClasses=" + scanned + " differs from productionClasses rows=" + productionSize);
		}
		if (freshClassesDir != null && Files.isDirectory(freshClassesDir)) {
			int scannedOnDisk = scanClassNames(freshClassesDir).size();
			if (scanned != scannedOnDisk) {
				issues.add("counts: scannedClasses=" + scanned + " differs from fresh classes on disk=" + scannedOnDisk);
			}
		}
	}

	private static void checkCount(Map<String, Object> counts, String key, int expected, List<String> issues) {
		int actual = counts.get(key) instanceof Number number ? number.intValue() : -1;
		if (actual != expected) {
			issues.add("counts " + key + ": recorded=" + actual + " recomputed=" + expected);
		}
	}

	private static int countExecutionRows(Object rawRows, String execution) {
		int count = 0;
		if (rawRows instanceof List<?> rows) {
			for (Object row : rows) {
				if (row instanceof Map<?, ?> map && execution.equals(map.get("execution"))) {
					count++;
				}
			}
		}
		return count;
	}

	@SuppressWarnings("unchecked")
	private static void compareRecorded(Map<String, Object> recorded, Map<String, Object> current, List<String> issues) {
		compareClassSection(recorded.get("harnessClasses"), current.get("harnessClasses"), "harnessClasses", issues);
		compareClassSection(recorded.get("productionClasses"), current.get("productionClasses"), "productionClasses",
				issues);
		compareBoundarySection(recorded.get("boundaryClasses"), current.get("boundaryClasses"), issues);
		Map<String, String> recordedLua = scriptShaMap(recorded.get("luaScripts"));
		Map<String, String> currentLua = scriptShaMap(current.get("luaScripts"));
		if (!recordedLua.equals(currentLua)) {
			issues.add("recorded luaScripts provenance differs from freshly captured Lua scripts");
		}
		Object recordedCounts = recorded.get("counts");
		Object currentCounts = current.get("counts");
		if (recordedCounts != null && !recordedCounts.equals(currentCounts)) {
			issues.add("recorded counts differ from freshly captured provenance counts");
		}
		if (recorded.containsKey("scannedClassCount")
				&& !java.util.Objects.equals(recorded.get("scannedClassCount"), current.get("scannedClassCount"))) {
			issues.add("recorded counts scannedClassCount differs from freshly captured value");
		}
	}

	private static void compareBoundarySection(Object recordedRaw, Object currentRaw, List<String> issues) {
		Map<String, Map<String, Object>> recorded = classMap(recordedRaw);
		Map<String, Map<String, Object>> current = classMap(currentRaw);
		if (!recorded.keySet().equals(current.keySet())) {
			issues.add("boundaryClasses: recorded class set differs from current provenance");
			return;
		}
		for (String binaryName : current.keySet()) {
			Map<String, Object> left = recorded.get(binaryName);
			Map<String, Object> right = current.get(binaryName);
			if (!String.valueOf(left.get("classSha256")).equals(String.valueOf(right.get("classSha256")))) {
				issues.add("boundaryClasses " + binaryName + ": recorded class SHA differs from current class SHA");
			}
			if (!String.valueOf(left.get("sourceSha256")).equals(String.valueOf(right.get("sourceSha256")))) {
				issues.add("boundaryClasses " + binaryName + ": recorded source SHA differs from current source SHA");
			}
			if (!String.valueOf(left.get("execution")).equals(String.valueOf(right.get("execution")))) {
				issues.add("boundaryClasses " + binaryName + ": recorded execution differs from current provenance");
			}
		}
	}

	private static void compareClassSection(Object recordedRaw, Object currentRaw, String label, List<String> issues) {
		Map<String, Map<String, Object>> recorded = classMap(recordedRaw);
		Map<String, Map<String, Object>> current = classMap(currentRaw);
		if (!recorded.keySet().equals(current.keySet())) {
			issues.add(label + ": recorded class set differs from current provenance");
			return;
		}
		for (String binaryName : current.keySet()) {
			Map<String, Object> left = recorded.get(binaryName);
			Map<String, Object> right = current.get(binaryName);
			if (!String.valueOf(left.get("classSha256")).equals(String.valueOf(right.get("classSha256")))) {
				issues.add(label + " " + binaryName + ": recorded class SHA differs from current class SHA");
			}
			if (!String.valueOf(left.get("sourceSha256")).equals(String.valueOf(right.get("sourceSha256")))) {
				issues.add(label + " " + binaryName + ": recorded source SHA differs from current source SHA");
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Map<String, Object>> classMap(Object raw) {
		Map<String, Map<String, Object>> out = new LinkedHashMap<>();
		if (raw instanceof List<?> rows) {
			for (Object row : rows) {
				if (row instanceof Map<?, ?> map) {
					out.put(String.valueOf(map.get("class")), (Map<String, Object>) map);
				}
			}
		}
		return out;
	}

	private static Map<String, String> scriptShaMap(Object raw) {
		Map<String, String> out = new LinkedHashMap<>();
		if (raw instanceof List<?> rows) {
			for (Object row : rows) {
				if (row instanceof Map<?, ?> map) {
					out.put(String.valueOf(map.get("class")) + "." + map.get("field"),
							String.valueOf(map.get("sha256")) + "|" + String.valueOf(map.get("execution")));
				}
			}
		}
		return out;
	}

	private static int sizeOf(Object raw) {
		return raw instanceof List<?> rows ? rows.size() : 0;
	}

	private static Path classpathClassesRoot() {
		try {
			URL location = RunStore.class.getProtectionDomain().getCodeSource().getLocation();
			if (location != null && "file".equals(location.getProtocol())) {
				Path path = Path.of(location.toURI());
				if (Files.isDirectory(path)) {
					return path.toAbsolutePath().normalize();
				}
			}
		}
		catch (Exception ignored) {
			// fall back to no scanned classes; verify still requires an explicit fresh classes dir
		}
		return null;
	}

	private static List<String> scanClassNames(Path classesRoot) {
		if (classesRoot == null || !Files.isDirectory(classesRoot)) {
			return List.of();
		}
		try (Stream<Path> files = Files.walk(classesRoot)) {
			return files.filter(Files::isRegularFile)
					.filter(path -> path.getFileName().toString().endsWith(".class"))
					.map(path -> classesRoot.relativize(path).toString().replace('\\', '/'))
					.map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
					.filter(name -> !name.equals("module-info") && !name.startsWith("META-INF."))
					.sorted()
					.toList();
		}
		catch (IOException ex) {
			return List.of();
		}
	}

	private static Map<String, Class<?>> loadWithoutInitialization(List<String> binaryNames) {
		ClassLoader loader = Thread.currentThread().getContextClassLoader();
		if (loader == null) {
			loader = ProductionProvenance.class.getClassLoader();
		}
		Map<String, Class<?>> loaded = new LinkedHashMap<>();
		for (String binaryName : binaryNames) {
			try {
				loaded.put(binaryName, Class.forName(binaryName, false, loader));
			}
			catch (ClassNotFoundException | LinkageError ex) {
				loaded.put(binaryName, null);
			}
		}
		return loaded;
	}

	private static String scriptShaByReflection(String owner, String field) {
		try {
			Class<?> type = Class.forName(owner, false, ProductionProvenance.class.getClassLoader());
			Field declared = type.getDeclaredField(field);
			declared.setAccessible(true);
			Object value = declared.get(null);
			if (value instanceof RedisScript<?> script) {
				return sha256(script.getScriptAsString().getBytes(StandardCharsets.UTF_8));
			}
			return "not a RedisScript";
		}
		catch (Exception ex) {
			return "error:" + ex.getClass().getSimpleName();
		}
	}

	private static Map<String, Object> gitEvidence(Path repoRoot) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("commit", git(repoRoot, "rev-parse", "HEAD"));
		out.put("branch", git(repoRoot, "branch", "--show-current"));
		Object status = git(repoRoot, "status", "--porcelain=v1");
		out.put("dirty", status instanceof String text && !text.isBlank());
		out.put("status", status);
		return out;
	}

	private static Object git(Path repoRoot, String... args) {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(List.of(args));
		try {
			Process process = new ProcessBuilder(command).directory(repoRoot.toFile()).start();
			String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			if (!process.waitFor(5L, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				return Map.of("error", "timeout");
			}
			int exit = process.exitValue();
			if (exit != 0) {
				return Map.of("error", "exit=" + exit, "detail", stderr);
			}
			return stdout;
		}
		catch (Exception ex) {
			return Map.of("error", ex.getClass().getSimpleName());
		}
	}

	private static Map<String, Object> classEvidence(Class<?> type, Path repoRoot, Path freshClassesDir) {
		return classEvidence(type.getName(), type, repoRoot, freshClassesDir);
	}

	private static Map<String, Object> classEvidence(String binaryName, Class<?> type, Path repoRoot,
			Path freshClassesDir) {
		Map<String, Object> out = new LinkedHashMap<>();
		String classResourcePath = binaryName.replace('.', '/') + ".class";
		out.put("class", binaryName);
		ClassResource resource = type == null ? new ClassResource(null, null, "unavailable")
				: resourceEvidence(type, classResourcePath);
		out.put("classSha256", resource.sha256());
		out.put("classResource", resource.url() == null ? "unavailable" : resource.url().toExternalForm());
		Path source = sourceForName(binaryName, repoRoot);
		String sourceRelative = source == null ? "unavailable"
				: repoRoot.relativize(source).toString().replace('\\', '/');
		out.put("source", sourceRelative);
		out.put("sourceSha256", source == null ? "unavailable" : fileSha256(source));
		if (freshClassesDir == null) {
			out.put("classFileSha256", "unavailable");
			out.put("loadedFromFreshClasses", false);
		}
		else {
			Path expected = freshClassesDir.resolve(classResourcePath);
			String freshSha = fileSha256(expected);
			out.put("classFileSha256", freshSha);
			boolean loadedFromFresh = resource.file() != null
					&& resource.file().toAbsolutePath().normalize().equals(expected.toAbsolutePath().normalize());
			out.put("loadedFromFreshClasses", loadedFromFresh);
		}
		return out;
	}

	private record ClassResource(URL url, Path file, String sha256) {
	}

	private static ClassResource resourceEvidence(Class<?> type, String resourcePath) {
		ClassLoader loader = type.getClassLoader();
		URL url = loader == null ? ClassLoader.getSystemResource(resourcePath) : loader.getResource(resourcePath);
		if (url == null) {
			return new ClassResource(null, null, "unavailable");
		}
		Path file = null;
		if ("file".equals(url.getProtocol())) {
			try {
				file = Path.of(url.toURI());
			}
			catch (Exception ignored) {
				file = null;
			}
		}
		try (InputStream input = url.openStream()) {
			return new ClassResource(url, file, sha256(input.readAllBytes()));
		}
		catch (Exception ex) {
			return new ClassResource(url, file, "error:" + ex.getClass().getSimpleName());
		}
	}

	private static Path sourceForName(String binaryName, Path repoRoot) {
		String topLevelName = binaryName.contains("$") ? binaryName.substring(0, binaryName.indexOf('$')) : binaryName;
		String sourceRoot = topLevelName.startsWith("com.example.configmgr.perf.")
				? "backend/src/test/java/" : "backend/src/main/java/";
		Path canonical = repoRoot.resolve(sourceRoot + topLevelName.replace('.', '/') + ".java");
		if (Files.isRegularFile(canonical)) {
			return canonical;
		}
		String simpleTopLevel = topLevelName.substring(topLevelName.lastIndexOf('.') + 1);
		String cacheKey = sourceRoot + "|" + simpleTopLevel;
		Path cached = SOURCE_INDEX.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		Path found = findSourceByDeclaration(repoRoot.resolve(sourceRoot), simpleTopLevel);
		if (found != null) {
			SOURCE_INDEX.put(cacheKey, found);
		}
		return found;
	}

	private static Path findSourceByDeclaration(Path root, String simpleTopLevel) {
		if (!Files.isDirectory(root)) {
			return null;
		}
		try (Stream<Path> files = Files.walk(root)) {
			for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".java")).toList()) {
				try {
					String source = Files.readString(file, StandardCharsets.UTF_8);
					if (declaresTopLevel(source, simpleTopLevel)) {
						return file;
					}
				}
				catch (IOException ignored) {
					// unreadable candidate is skipped; a missing source remains visible as unavailable
				}
			}
		}
		catch (IOException ignored) {
			return null;
		}
		return null;
	}

	private static boolean declaresTopLevel(String source, String simpleName) {
		java.util.regex.Matcher matcher = SOURCE_DECLARATION.matcher(source);
		while (matcher.find()) {
			if (simpleName.equals(matcher.group(1))) {
				return true;
			}
		}
		return false;
	}

	private static boolean isSha(String value) {
		return value != null && SHA256.matcher(value).matches();
	}

	private static String fileSha256(Path path) {
		if (path == null || !Files.isRegularFile(path)) {
			return "unavailable";
		}
		try {
			return sha256(Files.readAllBytes(path));
		}
		catch (IOException ex) {
			return "error:" + ex.getClass().getSimpleName();
		}
	}

	private static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static Path repoRoot() {
		Path current = Path.of("").toAbsolutePath().normalize();
		for (Path candidate = current; candidate != null; candidate = candidate.getParent()) {
			if (Files.exists(candidate.resolve(".git"))) {
				return candidate;
			}
		}
		return current;
	}

}
