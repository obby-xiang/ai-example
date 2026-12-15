package com.example.configmgr.perf.production;

import com.example.configmgr.perf.redis.HarnessMetrics;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.event.command.CommandFailedEvent;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.RedisCommand;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CommandObservationTest {

	@Test
	@SuppressWarnings("unchecked")
	void asyncCompletionUsesContextCapturedAtCommandStart() {
		HarnessMetrics metrics = new HarnessMetrics();
		CommandObservation observation = new CommandObservation(metrics);
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.GET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());

		CommandObservation.StageContext previous = observation.enterStage("scenario-a", "measure", "stage-1");
		observation.commandStarted(started);
		observation.restore(previous);

		CommandObservation.StageContext other = observation.enterStage("scenario-b", "cleanup", "other-stage");
		try {
			Thread.sleep(2L);
			observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
		finally {
			observation.restore(other);
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-a")).isNotNull();
		assertThat(snapshot.sample("scenario-a").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.sample("scenario-b")).isNull();
		assertThat(snapshot.phaseCounts().get("scenario-a")).containsEntry("measure", 1L);
		assertThat(snapshot.issues()).isEmpty();
		assertThat(metrics.summary("scenario-a").get("count")).isEqualTo(1L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void unexpectedLettuceFailureIsNotSilentlyMatchedToExpectedFault() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.SET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		CommandObservation.StageContext previous = observation.enterStage("scenario-x", "measure", "stage-x");
		observation.commandStarted(started);
		observation.commandFailed(new CommandFailedEvent(command, started.getContext(),
				new IllegalStateException("boom")));
		observation.restore(previous);

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.unexpectedFailures()).isEqualTo(1L);
		assertThat(snapshot.issues()).isNotEmpty();
		assertThat(snapshot.failures()).hasSize(1);
		assertThat(snapshot.failures().get(0)).containsEntry("expectedFaultId", null);
	}

	@Test
	void expectedFaultIsRecordedOnceWithIdAndReasonAndCountsAsMeasureSample() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		CommandObservation.ExpectedFault boundary;
		try (CommandObservation.Scope ignored = observation.scope("scenario-b", "measure")) {
			boundary = observation.expectFault("boundary", "get", "active-key");
			observation.recordExpectedFault(boundary, "get", System.nanoTime() - 1_000_000L);
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.issues()).isEmpty();
		assertThat(snapshot.unexpectedFailures()).isZero();
		assertThat(snapshot.expectedFaultsPlanned()).isEqualTo(1L);
		assertThat(snapshot.expectedFaultsFired()).isEqualTo(1L);
		assertThat(snapshot.unfiredFaults()).isEmpty();
		assertThat(snapshot.sample("scenario-b").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.failures()).hasSize(1);
		assertThat(snapshot.failures().get(0)).containsEntry("expectedFaultId", boundary.id());
		assertThat(String.valueOf(snapshot.failures().get(0).get("reason"))).contains("PERF_BOUNDARY_FAILURE");
	}

	@Test
	void injectedFaultWithoutPlannedRuleIsReportedAsIssue() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		try (CommandObservation.Scope ignored = observation.scope("scenario-c", "measure")) {
			observation.recordExpectedFault(
					new CommandObservation.ExpectedFault("unplanned", "PERF_INJECTED get", "fault_injection", "get", "k"),
					"get", System.nanoTime());
		}
		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.issues()).isNotEmpty();
		assertThat(snapshot.unexpectedFailures()).isEqualTo(1L);
	}

	@Test
	void commandStartedWithoutStageContextIsReportedAsIssue() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.GET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		observation.commandStarted(started);

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("missing_start_context") && issue.contains("GET"));
		assertThat(snapshot.failures()).isEmpty();
	}

	@Test
	@SuppressWarnings("unchecked")
	void completionDoesNotFallBackToCurrentThreadWhenStartHadNoContext() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.GET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		observation.commandStarted(started);
		try (CommandObservation.Scope ignored = observation.scope("scenario-b", "measure")) {
			observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-b")).isNull();
		assertThat(snapshot.phaseCounts().get("scenario-b")).isNull();
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("missing_start_context"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void completionWithoutStartEventContextRecordsUnmatchedIssue() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.SET);
		try (CommandObservation.Scope ignored = observation.scope("scenario-c", "measure")) {
			observation.commandSucceeded(new CommandSucceededEvent(command, new java.util.LinkedHashMap<>(), 0L, 0L));
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-c")).isNull();
		assertThat(snapshot.phaseCounts().get("scenario-c")).isNull();
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("unmatched_completion") && issue.contains("SET"));
	}

	@Test
	void plannedFaultWithoutFiringIsReportedAsIssue() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		CommandObservation.ExpectedFault expected;
		try (CommandObservation.Scope ignored = observation.scope("scenario-z", "measure")) {
			expected = observation.expectFault("fault_injection", "get", "never-fired");
		}
		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.unfiredFaults()).containsExactly(expected.id());
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("not fired") && issue.contains(expected.id()));
	}

	@Test
	@SuppressWarnings("unchecked")
	void wrapRunnablePropagatesCapturedStageContextToWorkerThread() throws Exception {
		HarnessMetrics metrics = new HarnessMetrics();
		CommandObservation observation = new CommandObservation(metrics);
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.GET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		java.lang.reflect.Method wrap = CommandObservation.class.getDeclaredMethod("wrap", Runnable.class);
		wrap.setAccessible(true);
		Runnable wrapped;
		try (CommandObservation.Scope ignored = observation.scope("scenario-worker", "measure")) {
			wrapped = (Runnable) wrap.invoke(observation, (Runnable) () -> {
				observation.commandStarted(started);
				observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
			});
			Thread worker = new Thread(wrapped, "perf-test-runnable-worker");
			worker.start();
			worker.join(5_000L);
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-worker")).isNotNull();
		assertThat(snapshot.sample("scenario-worker").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.phaseCounts().get("scenario-worker")).containsEntry("measure", 1L);
		assertThat(snapshot.issues()).isEmpty();
		assertThat(metrics.summary("scenario-worker").get("count")).isEqualTo(1L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void wrapCallablePropagatesCapturedStageContextToWorkerThread() throws Exception {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.PING);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		java.lang.reflect.Method wrap = CommandObservation.class.getDeclaredMethod("wrap", java.util.concurrent.Callable.class);
		wrap.setAccessible(true);
		java.util.concurrent.Callable<?> wrapped;
		try (CommandObservation.Scope ignored = observation.scope("scenario-callable", "measure")) {
			wrapped = (java.util.concurrent.Callable<?>) wrap.invoke(observation,
					(java.util.concurrent.Callable<String>) () -> {
						observation.commandStarted(started);
						observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
						return "done";
					});
			java.util.concurrent.Callable<?> finalWrapped = wrapped;
			Thread worker = new Thread(() -> {
				try {
					finalWrapped.call();
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			}, "perf-test-callable-worker");
			worker.start();
			worker.join(5_000L);
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-callable")).isNotNull();
		assertThat(snapshot.sample("scenario-callable").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.issues()).isEmpty();
	}

	@Test
	void snapshotFromMapReadsDecimalStringNumbers() {
		java.util.Map<String, Object> sample = new java.util.LinkedHashMap<>();
		sample.put("scenario", "recovery");
		sample.put("sampleCount", "543");
		sample.put("minMs", "1");
		sample.put("meanMs", "2");
		sample.put("p50Ms", "1");
		sample.put("p95Ms", "40");
		sample.put("p99Ms", "80");
		sample.put("maxMs", "108");
		java.util.Map<String, Object> raw = new java.util.LinkedHashMap<>();
		raw.put("samples", java.util.List.of(sample));
		raw.put("phaseCounts", java.util.Map.of("recovery", java.util.Map.of("measure", "543")));
		raw.put("failures", java.util.List.of());
		raw.put("issues", java.util.List.of());
		raw.put("unexpectedFailures", "0");
		raw.put("expectedFaultsPlanned", "1");
		raw.put("expectedFaultsFired", "1");
		raw.put("unfiredFaults", java.util.List.of());
		raw.put("scriptCacheMisses", "2");

		CommandObservation.ObservationSnapshot snapshot = CommandObservation.snapshotFromMap(raw);
		assertThat(snapshot.sample("recovery")).isNotNull();
		assertThat(snapshot.sample("recovery").sampleCount()).isEqualTo(543L);
		assertThat(snapshot.sample("recovery").p95Ms()).isEqualTo(40L);
		assertThat(snapshot.phaseCounts().get("recovery")).containsEntry("measure", 543L);
		assertThat(snapshot.expectedFaultsPlanned()).isEqualTo(1L);
		assertThat(snapshot.expectedFaultsFired()).isEqualTo(1L);
		assertThat(snapshot.scriptCacheMisses()).isEqualTo(2L);
		assertThat(snapshot.toMap()).containsEntry("scriptCacheMisses", 2L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void evalShaNoScriptIsRecordedAsScriptCacheMissNotUnexpectedFailure() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> evalSha = mock(RedisCommand.class);
		when(evalSha.getType()).thenReturn(CommandType.EVALSHA);
		RedisCommand<Object, Object, Object> eval = mock(RedisCommand.class);
		when(eval.getType()).thenReturn(CommandType.EVAL);
		try (CommandObservation.Scope ignored = observation.scope("scenario-script", "measure")) {
			CommandStartedEvent shaStarted = new CommandStartedEvent(evalSha, System.currentTimeMillis());
			observation.commandStarted(shaStarted);
			observation.commandFailed(new CommandFailedEvent(evalSha, shaStarted.getContext(),
					new IllegalStateException("NOSCRIPT No matching script. Please use EVAL.")));
			CommandStartedEvent evalStarted = new CommandStartedEvent(eval, System.currentTimeMillis());
			observation.commandStarted(evalStarted);
			observation.commandSucceeded(new CommandSucceededEvent(eval, evalStarted.getContext(), 0L, 0L));
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.scriptCacheMisses()).isEqualTo(1L);
		assertThat(snapshot.unexpectedFailures()).isZero();
		assertThat(snapshot.issues()).isEmpty();
		assertThat(snapshot.failures()).isEmpty();
		assertThat(snapshot.sample("scenario-script").sampleCount()).isEqualTo(1L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void completionAfterScenarioScopeCloseIsStaleAndNotAValidSample() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		RedisCommand<Object, Object, Object> command = mock(RedisCommand.class);
		when(command.getType()).thenReturn(CommandType.GET);
		CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
		try (CommandObservation.Scope ignored = observation.scope("scenario-closed", "measure")) {
			observation.commandStarted(started);
		}
		try (CommandObservation.Scope ignored = observation.scope("scenario-next", "measure")) {
			observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-closed")).isNull();
		assertThat(snapshot.sample("scenario-next")).isNull();
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("stale_context")
				&& issue.contains("scenario=scenario-closed"));
		assertThat(snapshot.issues()).noneMatch(issue -> issue.contains("missing_start_context"));
		assertThat(snapshot.issues()).noneMatch(issue -> issue.contains("unmatched_completion"));
	}

}
