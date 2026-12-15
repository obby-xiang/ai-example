package com.example.configmgr.perf.production;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import com.example.configmgr.perf.redis.HarnessMetrics;
import com.example.configmgr.perf.redis.LatencyStats;
import io.lettuce.core.event.command.CommandFailedEvent;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.RedisCommand;
import org.apache.commons.lang3.StringUtils;

/**
 * Unified real Redis command observation: Lettuce command timing/failures plus P1/fault boundary injections.
 * Async completions use the scenario/stage context captured when the command started.
 */
final class CommandObservation extends ProductionCommandMetrics implements CommandListener {

	private static final String CTX_START = "perf.obs.startNanos";

	private static final String CTX_STAGE = "perf.obs.stageContext";

	private static final String CTX_COMMAND = "perf.obs.command";

	private static final String CTX_STALE = "perf.obs.staleScenario";

	record StageContext(String scenario, String phase, String stage, long lifecycleId) {

		StageContext(String scenario, String phase, String stage) {
			this(scenario, phase, stage, 0L);
		}
	}

	record ExpectedFault(String id, String reason, String source, String operation, String keyPart) {
	}

	record FailureObservation(String scenario, String phase, String stage, String command, String source,
			String expectedFaultId, String reason, String detail, long durationNanos) {

		Map<String, Object> toMap() {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("scenario", this.scenario);
			row.put("phase", this.phase);
			row.put("stage", this.stage);
			row.put("command", this.command);
			row.put("source", this.source);
			row.put("expectedFaultId", this.expectedFaultId);
			row.put("reason", this.reason);
			row.put("detail", this.detail);
			row.put("durationNanos", this.durationNanos);
			return row;
		}
	}

	record ScenarioSamples(long sampleCount, long minMs, long meanMs, long p50Ms, long p95Ms, long p99Ms, long maxMs) {

		static ScenarioSamples fromStats(LatencyStats stats) {
			return new ScenarioSamples(stats.count(), stats.minMs(), stats.meanMs(), stats.p50Ms(), stats.p95Ms(),
					stats.p99Ms(), stats.maxMs());
		}

		Map<String, Object> toMap(String scenario) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("scenario", scenario);
			row.put("sampleCount", this.sampleCount);
			row.put("minMs", this.minMs);
			row.put("meanMs", this.meanMs);
			row.put("p50Ms", this.p50Ms);
			row.put("p95Ms", this.p95Ms);
			row.put("p99Ms", this.p99Ms);
			row.put("maxMs", this.maxMs);
			return row;
		}
	}

	static final class ObservationSnapshot {

		private final Map<String, ScenarioSamples> samples;

		private final Map<String, Map<String, Long>> phaseCounts;

		private final List<Map<String, Object>> failures;

		private final List<String> issues;

		private final long unexpectedFailures;

		private final long expectedFaultsPlanned;

		private final long expectedFaultsFired;

		private final List<String> unfiredFaults;

		private final long scriptCacheMisses;

		private ObservationSnapshot(Map<String, ScenarioSamples> samples,
				Map<String, Map<String, Long>> phaseCounts, List<Map<String, Object>> failures, List<String> issues,
				long unexpectedFailures, long expectedFaultsPlanned, long expectedFaultsFired,
				List<String> unfiredFaults, long scriptCacheMisses) {
			this.samples = samples;
			this.phaseCounts = phaseCounts;
			this.failures = failures;
			this.issues = issues;
			this.unexpectedFailures = unexpectedFailures;
			this.expectedFaultsPlanned = expectedFaultsPlanned;
			this.expectedFaultsFired = expectedFaultsFired;
			this.unfiredFaults = unfiredFaults;
			this.scriptCacheMisses = scriptCacheMisses;
		}

		Map<String, ScenarioSamples> samples() {
			return this.samples;
		}

		ScenarioSamples sample(String scenario) {
			return this.samples.get(scenario);
		}

		Map<String, Map<String, Long>> phaseCounts() {
			return this.phaseCounts;
		}

		List<Map<String, Object>> failures() {
			return this.failures;
		}

		List<String> issues() {
			return this.issues;
		}

		long unexpectedFailures() {
			return this.unexpectedFailures;
		}

		long expectedFaultsPlanned() {
			return this.expectedFaultsPlanned;
		}

		long expectedFaultsFired() {
			return this.expectedFaultsFired;
		}

		List<String> unfiredFaults() {
			return this.unfiredFaults;
		}

		long scriptCacheMisses() {
			return this.scriptCacheMisses;
		}

		Map<String, Object> toMap() {
			Map<String, Object> out = new LinkedHashMap<>();
			List<Map<String, Object>> sampleRows = new ArrayList<>();
			for (Map.Entry<String, ScenarioSamples> entry : this.samples.entrySet()) {
				sampleRows.add(entry.getValue().toMap(entry.getKey()));
			}
			out.put("samples", sampleRows);
			out.put("phaseCounts", this.phaseCounts);
			out.put("failures", this.failures);
			out.put("issues", this.issues);
			out.put("unexpectedFailures", this.unexpectedFailures);
			out.put("expectedFaultsPlanned", this.expectedFaultsPlanned);
			out.put("expectedFaultsFired", this.expectedFaultsFired);
			out.put("unfiredFaults", this.unfiredFaults);
			out.put("scriptCacheMisses", this.scriptCacheMisses);
			return out;
		}
	}

	private final HarnessMetrics metrics;

	private final ThreadLocal<StageContext> current = new ThreadLocal<>();

	private final Map<String, List<Long>> measureLatencies = new ConcurrentHashMap<>();

	private final Map<String, Map<String, AtomicLong>> phaseCounts = new ConcurrentHashMap<>();

	private final List<FailureObservation> failures = new CopyOnWriteArrayList<>();

	private final Map<String, ExpectedFault> plannedFaults = new ConcurrentHashMap<>();

	private final List<ExpectedFault> plannedOrder = new CopyOnWriteArrayList<>();

	private final Map<String, Integer> firedFaults = new ConcurrentHashMap<>();

	private final ConcurrentLinkedQueue<String> unexpectedFailureDetails = new ConcurrentLinkedQueue<>();

	private final Map<String, AtomicLong> missingStartContexts = new ConcurrentHashMap<>();

	private final ConcurrentLinkedQueue<String> unmatchedCompletionDetails = new ConcurrentLinkedQueue<>();

	private final Map<Long, Boolean> activeLifecycles = new ConcurrentHashMap<>();

	private final AtomicLong lifecycleSequence = new AtomicLong();

	private final ThreadLocal<String> staleScenarioMarker = new ThreadLocal<>();

	private final Map<String, AtomicLong> staleContexts = new ConcurrentHashMap<>();

	private final AtomicLong scriptCacheMisses = new AtomicLong();

	private volatile StageContext activeScenarioContext;

	private final Object faultPlanLock = new Object();

	CommandObservation(HarnessMetrics metrics) {
		this.metrics = metrics;
	}

	StageContext enterStage(String scenario, String phase, String stage) {
		StageContext previous = this.current.get();
		long lifecycleId = lifecycleIdFor(scenario, previous);
		this.current.set(new StageContext(scenario, phase, stage, lifecycleId));
		return previous;
	}

	private long lifecycleIdFor(String scenario, StageContext previous) {
		StageContext active = this.activeScenarioContext;
		if (active != null && active.scenario().equals(scenario) && isLifecycleActive(active)) {
			return active.lifecycleId();
		}
		if (previous != null && previous.scenario().equals(scenario) && isLifecycleActive(previous)) {
			return previous.lifecycleId();
		}
		return 0L;
	}

	StageContext currentContext() {
		return this.current.get();
	}

	StageContext activeScenarioContext() {
		return this.activeScenarioContext;
	}

	private boolean isLifecycleActive(StageContext context) {
		return context == null || context.lifecycleId() <= 0L
				|| this.activeLifecycles.containsKey(context.lifecycleId());
	}

	void restore(StageContext previous) {
		if (previous == null) {
			this.current.remove();
		}
		else {
			this.current.set(previous);
		}
	}

	Scope scope(String scenario, String phase) {
		long lifecycleId = this.lifecycleSequence.incrementAndGet();
		StageContext context = new StageContext(scenario, phase, "direct", lifecycleId);
		StageContext previousThread = this.current.get();
		StageContext previousActive = this.activeScenarioContext;
		this.activeLifecycles.put(lifecycleId, Boolean.TRUE);
		this.activeScenarioContext = context;
		this.current.set(context);
		return new Scope(previousThread, context, previousActive);
	}

	Runnable wrap(Runnable task) {
		StageContext captured = this.current.get();
		return () -> runWithContext(captured, task);
	}

	<T> Callable<T> wrap(Callable<T> task) {
		StageContext captured = this.current.get();
		return () -> {
			StageContext previous = this.current.get();
			setCurrent(captured);
			try {
				return task.call();
			}
			finally {
				restore(previous);
			}
		};
	}

	private void runWithContext(StageContext captured, Runnable task) {
		StageContext previous = this.current.get();
		setCurrent(captured);
		try {
			task.run();
		}
		finally {
			restore(previous);
		}
	}

	private void setCurrent(StageContext context) {
		if (context == null) {
			this.current.remove();
		}
		else {
			this.current.set(context);
		}
	}

	final class Scope implements AutoCloseable {

		private final StageContext previous;

		private final StageContext context;

		private final StageContext previousActive;

		private Scope(StageContext previous, StageContext context, StageContext previousActive) {
			this.previous = previous;
			this.context = context;
			this.previousActive = previousActive;
		}

		StageContext context() {
			return this.context;
		}

		@Override
		public void close() {
			CommandObservation.this.activeLifecycles.remove(this.context.lifecycleId());
			if (CommandObservation.this.activeScenarioContext != null
					&& CommandObservation.this.activeScenarioContext.lifecycleId() == this.context.lifecycleId()) {
				CommandObservation.this.activeScenarioContext = this.previousActive;
			}
			restore(this.previous);
		}
	}

	ExpectedFault expectFault(String source, String operation, String keyPart) {
		String normalizedKey = keyPart == null ? "" : keyPart;
		String baseId = source + ":" + operation + (StringUtils.isBlank(normalizedKey) ? "" : ":" + normalizedKey);
		String reason = ("boundary".equals(source) ? "PERF_BOUNDARY_FAILURE " : "PERF_INJECTED ") + operation
				+ " " + normalizedKey;
		synchronized (this.faultPlanLock) {
			String id = baseId;
			int suffix = 1;
			while (this.plannedFaults.containsKey(id)) {
				suffix++;
				id = baseId + "#" + suffix;
			}
			ExpectedFault expected = new ExpectedFault(id, reason, source, operation, normalizedKey);
			this.plannedFaults.put(id, expected);
			this.plannedOrder.add(expected);
			return expected;
		}
	}

	@FunctionalInterface
	interface ConnectionAction {

		Object call() throws Throwable;

	}

	Object invokeConnection(StageContext binding, String command, boolean recordStale, ConnectionAction action)
			throws Throwable {
		StageContext current = this.current.get();
		String stale = null;
		StageContext effective = null;
		if (current != null && !isLifecycleActive(current)) {
			stale = current.scenario();
		}
		else if (binding != null) {
			if (!isLifecycleActive(binding)) {
				stale = binding.scenario();
			}
			else if (current != null && binding.scenario().equals(current.scenario())) {
				effective = current;
			}
			else {
				effective = binding;
			}
		}
		else if (current != null) {
			effective = current;
		}
		if (stale != null) {
			return runStale(stale, command, recordStale, action);
		}
		if (effective == null) {
			return action.call();
		}
		StageContext previous = this.current.get();
		this.current.set(effective);
		try {
			return action.call();
		}
		finally {
			restore(previous);
		}
	}

	private Object runStale(String scenario, String command, boolean recordStale, ConnectionAction action)
			throws Throwable {
		if (recordStale) {
			recordStaleContext(scenario, command);
		}
		String previousStale = this.staleScenarioMarker.get();
		StageContext previousCurrent = this.current.get();
		this.staleScenarioMarker.set(scenario);
		this.current.remove();
		try {
			return action.call();
		}
		finally {
			restore(previousCurrent);
			if (previousStale == null) {
				this.staleScenarioMarker.remove();
			}
			else {
				this.staleScenarioMarker.set(previousStale);
			}
		}
	}

	private void recordStaleContext(String scenario, String command) {
		String scenarioName = scenario == null ? "unknown" : scenario;
		String commandName = command == null || command.isBlank() ? "unknown" : command;
		this.staleContexts.computeIfAbsent(scenarioName + "\t" + commandName, ignored -> new AtomicLong())
				.incrementAndGet();
	}

	void recordExpectedFault(ExpectedFault expected, String command, long startNanos) {
		StageContext context = this.current.get();
		if (context != null && !isLifecycleActive(context)) {
			recordStaleContext(context.scenario(), expected.operation());
			return;
		}
		long duration = Math.max(0L, System.nanoTime() - startNanos);
		this.firedFaults.merge(expected.id(), 1, Integer::sum);
		recordFailure(context, command == null || command.isBlank() ? expected.operation() : command, duration,
				expected.source(), expected.id(), expected.reason(), expected.reason());
	}

	@Override
	public void commandStarted(CommandStartedEvent event) {
		RedisCommand<?, ?, ?> command = event.getCommand();
		onCommandStarted(command);
		String commandName = String.valueOf(command.getType());
		Map<String, Object> eventContext = event.getContext();
		eventContext.put(CTX_START, System.nanoTime());
		eventContext.put(CTX_COMMAND, commandName);
		String staleScenario = this.staleScenarioMarker.get();
		if (staleScenario != null) {
			eventContext.put(CTX_STALE, staleScenario);
			return;
		}
		StageContext context = this.current.get();
		if (context != null && !isLifecycleActive(context)) {
			recordStaleContext(context.scenario(), commandName);
			eventContext.put(CTX_STALE, context.scenario());
			return;
		}
		if (context == null) {
			this.missingStartContexts.computeIfAbsent(commandName, ignored -> new AtomicLong()).incrementAndGet();
		}
		else {
			eventContext.put(CTX_STAGE, context);
		}
	}

	@Override
	public void commandSucceeded(CommandSucceededEvent event) {
		Completion completion = completion(event.getCommand(), event.getContext());
		if (completion.stale()) {
			return;
		}
		long duration = completion.startNanos() > 0L
				? Math.max(0L, System.nanoTime() - completion.startNanos())
				: event.getDuration(java.util.concurrent.TimeUnit.NANOSECONDS);
		if (!completion.startObserved()) {
			this.unmatchedCompletionDetails.add("unmatched_completion command=" + completion.command()
					+ " outcome=success durationNanos=" + duration);
		}
		recordSuccess(completion.context(), completion.command(), duration);
	}

	@Override
	public void commandFailed(CommandFailedEvent event) {
		Completion completion = completion(event.getCommand(), event.getContext());
		if (completion.stale()) {
			return;
		}
		long duration = completion.startNanos() > 0L
				? Math.max(0L, System.nanoTime() - completion.startNanos())
				: 0L;
		Throwable cause = event.getCause();
		String detail = cause == null ? "command failed"
				: cause.getClass().getSimpleName() + ": " + cause.getMessage();
		if (!completion.startObserved()) {
			this.unmatchedCompletionDetails.add("unmatched_completion command=" + completion.command()
					+ " outcome=failure durationNanos=" + duration + " detail=" + detail);
		}
		if (isEvalShaNoScript(completion.command(), cause)) {
			this.scriptCacheMisses.incrementAndGet();
			onCommandFailed();
			countPhase(completion.context());
			return;
		}
		recordFailure(completion.context(), completion.command(), duration, "lettuce", null, null, detail);
	}

	private static boolean isEvalShaNoScript(String command, Throwable cause) {
		if (!"EVALSHA".equalsIgnoreCase(command)) {
			return false;
		}
		Throwable cursor = cause;
		int depth = 0;
		while (cursor != null && depth < 16) {
			String message = cursor.getMessage();
			if (message != null && message.toUpperCase(Locale.ROOT).contains("NOSCRIPT")) {
				return true;
			}
			cursor = cursor.getCause();
			depth++;
		}
		return false;
	}

	private Completion completion(RedisCommand<?, ?, ?> command, Map<String, Object> eventContext) {
		boolean startObserved = eventContext.get(CTX_START) instanceof Number;
		long start = eventContext.get(CTX_START) instanceof Number number ? number.longValue() : -1L;
		String commandName = eventContext.get(CTX_COMMAND) instanceof String text ? text : String.valueOf(command.getType());
		StageContext context = eventContext.get(CTX_STAGE) instanceof StageContext stage ? stage : null;
		boolean stale = eventContext.get(CTX_STALE) instanceof String;
		return new Completion(start, commandName, context, startObserved, stale);
	}

	private record Completion(long startNanos, String command, StageContext context, boolean startObserved,
			boolean stale) {
	}

	void recordSuccess(StageContext context, String command, long durationNanos) {
		if (context != null && !isLifecycleActive(context)) {
			recordStaleContext(context.scenario(), command);
			return;
		}
		countPhase(context);
		if (context != null && "measure".equals(context.phase())) {
			addMeasureSample(context.scenario(), durationNanos);
		}
	}

	private void recordFailure(StageContext context, String command, long durationNanos, String source,
			String expectedFaultId, String reason, String detail) {
		if (context != null && !isLifecycleActive(context)) {
			recordStaleContext(context.scenario(), command);
			return;
		}
		onCommandFailed();
		countPhase(context);
		FailureObservation failure = new FailureObservation(
				context == null ? null : context.scenario(),
				context == null ? null : context.phase(),
				context == null ? null : context.stage(),
				command, source, expectedFaultId, reason, detail, durationNanos);
		this.failures.add(failure);
		if (context != null && "measure".equals(context.phase())) {
			addMeasureSample(context.scenario(), durationNanos);
		}
		if (StringUtils.isBlank(expectedFaultId) || StringUtils.isBlank(reason)) {
			this.unexpectedFailureDetails.add("unexpected failure scenario=" + failure.scenario() + " stage="
					+ failure.stage() + " command=" + command + " detail=" + detail);
		}
		else if (!this.plannedFaults.containsKey(expectedFaultId)) {
			this.unexpectedFailureDetails.add("failure references unplanned expectedFaultId=" + expectedFaultId
					+ " scenario=" + failure.scenario() + " command=" + command);
		}
	}

	private void countPhase(StageContext context) {
		if (context == null) {
			return;
		}
		String phase = context.phase() == null ? "unknown" : context.phase();
		this.phaseCounts
				.computeIfAbsent(context.scenario(), ignored -> new ConcurrentHashMap<>())
				.computeIfAbsent(phase, ignored -> new AtomicLong())
				.incrementAndGet();
	}

	private void addMeasureSample(String scenario, long durationNanos) {
		this.measureLatencies.computeIfAbsent(scenario, ignored -> Collections.synchronizedList(new ArrayList<>()))
				.add(Math.max(0L, durationNanos));
		if (this.metrics != null) {
			this.metrics.commandLatency(scenario, Math.max(0L, durationNanos));
		}
	}

	long measureSampleCount(String scenario) {
		List<Long> samples = this.measureLatencies.get(scenario);
		if (samples == null) {
			return 0L;
		}
		synchronized (samples) {
			return samples.size();
		}
	}

	LatencyStats measureStats(String scenario) {
		List<Long> samples = this.measureLatencies.get(scenario);
		if (samples == null) {
			return LatencyStats.of(List.of());
		}
		synchronized (samples) {
			return LatencyStats.of(samples);
		}
	}

	long phaseCount(String scenario, String phase) {
		Map<String, AtomicLong> counts = this.phaseCounts.get(scenario);
		if (counts == null || !counts.containsKey(phase)) {
			return 0L;
		}
		return counts.get(phase).get();
	}

	ObservationSnapshot snapshotData() {
		Map<String, ScenarioSamples> samples = new LinkedHashMap<>();
		for (String scenario : this.measureLatencies.keySet()) {
			samples.put(scenario, ScenarioSamples.fromStats(measureStats(scenario)));
		}
		Map<String, Map<String, Long>> phases = new LinkedHashMap<>();
		for (Map.Entry<String, Map<String, AtomicLong>> entry : this.phaseCounts.entrySet()) {
			Map<String, Long> counts = new LinkedHashMap<>();
			for (Map.Entry<String, AtomicLong> phase : entry.getValue().entrySet()) {
				counts.put(phase.getKey(), phase.getValue().get());
			}
			phases.put(entry.getKey(), counts);
		}
		List<Map<String, Object>> failureRows = new ArrayList<>();
		for (FailureObservation failure : this.failures) {
			failureRows.add(failure.toMap());
		}
		List<String> issues = new ArrayList<>(this.unexpectedFailureDetails);
		for (Map.Entry<String, AtomicLong> entry : this.missingStartContexts.entrySet()) {
			issues.add("missing_start_context command=" + entry.getKey() + " count=" + entry.getValue().get());
		}
		for (Map.Entry<String, AtomicLong> entry : this.staleContexts.entrySet()) {
			String[] parts = entry.getKey().split("\t", 2);
			issues.add("stale_context scenario=" + parts[0] + " command=" + (parts.length > 1 ? parts[1] : "unknown")
					+ " count=" + entry.getValue().get());
		}
		issues.addAll(this.unmatchedCompletionDetails);
		long fired = 0L;
		List<String> unfired = new ArrayList<>();
		for (ExpectedFault expected : this.plannedOrder) {
			int count = this.firedFaults.getOrDefault(expected.id(), 0);
			fired += count;
			if (count == 0) {
				unfired.add(expected.id());
				issues.add("expected fault not fired id=" + expected.id() + " source=" + expected.source()
						+ " operation=" + expected.operation());
			}
			if (count > 1) {
				issues.add("expected fault fired more than once id=" + expected.id() + " count=" + count);
			}
		}
		return new ObservationSnapshot(samples, phases, failureRows, List.copyOf(new LinkedHashSet<>(issues)),
				this.unexpectedFailureDetails.size(), this.plannedOrder.size(), fired, unfired,
				this.scriptCacheMisses.get());
	}

	static ObservationSnapshot snapshotFromMap(Map<String, Object> raw) {
		if (raw == null) {
			return new ObservationSnapshot(Map.of(), Map.of(), List.of(), List.of(), 0L, 0L, 0L, List.of(), 0L);
		}
		Map<String, ScenarioSamples> samples = new LinkedHashMap<>();
		if (raw.get("samples") instanceof List<?> rows) {
			for (Object row : rows) {
				if (row instanceof Map<?, ?> map) {
					samples.put(String.valueOf(map.get("scenario")), new ScenarioSamples(
							longValue(map.get("sampleCount")), longValue(map.get("minMs")),
							longValue(map.get("meanMs")), longValue(map.get("p50Ms")), longValue(map.get("p95Ms")),
							longValue(map.get("p99Ms")), longValue(map.get("maxMs"))));
				}
			}
		}
		Map<String, Map<String, Long>> phases = new LinkedHashMap<>();
		if (raw.get("phaseCounts") instanceof Map<?, ?> phaseMap) {
			for (Map.Entry<?, ?> entry : phaseMap.entrySet()) {
				Map<String, Long> counts = new LinkedHashMap<>();
				if (entry.getValue() instanceof Map<?, ?> countMap) {
					for (Map.Entry<?, ?> count : countMap.entrySet()) {
						counts.put(String.valueOf(count.getKey()), longValue(count.getValue()));
					}
				}
				phases.put(String.valueOf(entry.getKey()), counts);
			}
		}
		List<Map<String, Object>> failures = new ArrayList<>();
		if (raw.get("failures") instanceof List<?> rows) {
			for (Object row : rows) {
				if (row instanceof Map<?, ?> map) {
					Map<String, Object> copy = new LinkedHashMap<>();
					for (Map.Entry<?, ?> entry : map.entrySet()) {
						copy.put(String.valueOf(entry.getKey()), entry.getValue());
					}
					failures.add(copy);
				}
			}
		}
		List<String> issues = new ArrayList<>();
		if (raw.get("issues") instanceof List<?> rows) {
			for (Object row : rows) {
				issues.add(String.valueOf(row));
			}
		}
		List<String> unfired = new ArrayList<>();
		if (raw.get("unfiredFaults") instanceof List<?> rows) {
			for (Object row : rows) {
				unfired.add(String.valueOf(row));
			}
		}
		return new ObservationSnapshot(samples, phases, failures, List.copyOf(issues),
				longValue(raw.get("unexpectedFailures")), longValue(raw.get("expectedFaultsPlanned")),
				longValue(raw.get("expectedFaultsFired")), List.copyOf(unfired),
				longValue(raw.get("scriptCacheMisses")));
	}

	static Map<String, Object> emptySnapshotMap() {
		return snapshotFromMap(null).toMap();
	}

	private static long longValue(Object value) {
		if (value instanceof Number number) {
			return number.longValue();
		}
		if (value instanceof CharSequence text) {
			String trimmed = text.toString().trim();
			if (!trimmed.isEmpty()) {
				try {
					return Long.parseLong(trimmed);
				}
				catch (NumberFormatException ignored) {
					return 0L;
				}
			}
		}
		return 0L;
	}

}
