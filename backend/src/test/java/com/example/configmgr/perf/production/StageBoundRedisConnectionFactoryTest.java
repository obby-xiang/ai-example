package com.example.configmgr.perf.production;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.configmgr.perf.redis.HarnessMetrics;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.event.command.CommandSucceededEvent;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisCommand;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisHashCommands;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StageBoundRedisConnectionFactoryTest {

	@Test
	void activeScenarioCountsOldConnectionAndCursorAreStaleAfterCloseAndDoNotLeakIntoNextScenario() {
		HarnessMetrics metrics = new HarnessMetrics();
		CommandObservation observation = new CommandObservation(metrics);
		FakeRedis fake = new FakeRedis(observation);
		StageBoundRedisConnectionFactory bound = new StageBoundRedisConnectionFactory(fake.factory, observation);
		assertThat(bound).isInstanceOf(org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class);

		RedisConnection oldConnection;
		Cursor<byte[]> oldCursor;
		try (CommandObservation.Scope ignored = observation.scope("scenario-a", "measure")) {
			oldConnection = bound.getConnection();
			assertThat(oldConnection.get(bytes("k"))).isEqualTo(bytes("v"));
			RedisKeyCommands keys = oldConnection.keyCommands();
			oldCursor = keys.scan(ScanOptions.scanOptions().build());
			assertThat(oldCursor.hasNext()).isTrue();
			assertThat(oldCursor.next()).isEqualTo(bytes("k"));
		}

		try (CommandObservation.Scope ignored = observation.scope("scenario-b", "measure")) {
			RedisConnection newConnection = bound.getConnection();
			assertThat(newConnection.get(bytes("k"))).isEqualTo(bytes("v"));

			assertThat(oldConnection.get(bytes("k"))).isEqualTo(bytes("v"));
			assertThat(oldCursor.hasNext()).isFalse();
			oldCursor.close();
		}

		assertThat(fake.cursorCloseCalls.get()).isEqualTo(1);
		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-a")).isNotNull();
		assertThat(snapshot.sample("scenario-a").sampleCount()).isEqualTo(2L);
		assertThat(snapshot.sample("scenario-b")).isNotNull();
		assertThat(snapshot.sample("scenario-b").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("stale_context")
				&& issue.contains("scenario=scenario-a"));
		assertThat(snapshot.issues()).noneMatch(issue -> issue.contains("missing_start_context"));
		assertThat(snapshot.issues()).noneMatch(issue -> issue.contains("scenario=scenario-b"));
		assertThat(snapshot.failures()).isEmpty();
	}

	@Test
	void clusterConnectionIsAlsoBoundAndStaleAfterScenarioClose() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		FakeRedis fake = new FakeRedis(observation);
		StageBoundRedisConnectionFactory bound = new StageBoundRedisConnectionFactory(fake.factory, observation);

		RedisClusterConnection oldCluster;
		try (CommandObservation.Scope ignored = observation.scope("scenario-cluster-a", "measure")) {
			oldCluster = bound.getClusterConnection();
			assertThat(oldCluster.ping()).isEqualTo("PONG");
		}
		try (CommandObservation.Scope ignored = observation.scope("scenario-cluster-b", "measure")) {
			RedisClusterConnection current = bound.getClusterConnection();
			assertThat(current.ping()).isEqualTo("PONG");
			assertThat(oldCluster.ping()).isEqualTo("PONG");
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.sample("scenario-cluster-a").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.sample("scenario-cluster-b").sampleCount()).isEqualTo(1L);
		assertThat(snapshot.issues()).anyMatch(issue -> issue.contains("stale_context")
				&& issue.contains("scenario=scenario-cluster-a"));
		assertThat(snapshot.issues()).noneMatch(issue -> issue.contains("missing_start_context"));
	}

	@Test
	void subCommandFaultInjectionIsRecordedExactlyOnceInsideStageBoundContext() {
		CommandObservation observation = new CommandObservation(new HarnessMetrics());
		FakeRedis fake = new FakeRedis(observation);
		FaultInjectingConnectionFactory faults = new FaultInjectingConnectionFactory(fake.factory, observation);
		StageBoundRedisConnectionFactory bound = new StageBoundRedisConnectionFactory(faults, observation);

		try (CommandObservation.Scope ignored = observation.scope("scenario-fault", "measure")) {
			faults.failNext("hget", "");
			RedisConnection connection = bound.getConnection();
			RedisHashCommands hashes = connection.hashCommands();
			Throwable first = catchThrowable(() -> hashes.hGet(bytes("h"), bytes("f")));
			assertThat(first).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("PERF_INJECTED hget");
			assertThat(hashes.hGet(bytes("h"), bytes("f"))).isEqualTo(bytes("v"));
		}

		CommandObservation.ObservationSnapshot snapshot = observation.snapshotData();
		assertThat(snapshot.expectedFaultsPlanned()).isEqualTo(1L);
		assertThat(snapshot.expectedFaultsFired()).isEqualTo(1L);
		assertThat(snapshot.unexpectedFailures()).isZero();
		assertThat(snapshot.issues()).isEmpty();
		assertThat(snapshot.failures()).hasSize(1);
		assertThat(snapshot.failures().get(0)).containsEntry("scenario", "scenario-fault");
		assertThat(snapshot.sample("scenario-fault")).isNotNull();
		assertThat(snapshot.sample("scenario-fault").sampleCount()).isEqualTo(2L);
	}

	private static byte[] bytes(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	private static final class FakeRedis {

		private final RedisConnectionFactory factory;

		private final AtomicInteger cursorCloseCalls = new AtomicInteger();

		private FakeRedis(CommandObservation observation) {
			Map<CommandType, RedisCommand<Object, Object, Object>> commands = new HashMap<>();
			AtomicBoolean cursorOpen = new AtomicBoolean(true);
			AtomicInteger remaining = new AtomicInteger(1);
			Cursor<byte[]> cursor = (Cursor<byte[]>) Proxy.newProxyInstance(
					StageBoundRedisConnectionFactoryTest.class.getClassLoader(), new Class<?>[] { Cursor.class },
					(proxy, method, args) -> handleCursor(proxy, method, args, observation, commands, cursorOpen,
							remaining, this.cursorCloseCalls));
			RedisKeyCommands keyCommands = (RedisKeyCommands) Proxy.newProxyInstance(
					StageBoundRedisConnectionFactoryTest.class.getClassLoader(),
					new Class<?>[] { RedisKeyCommands.class },
					(proxy, method, args) -> handleKeyCommands(proxy, method, args, cursor));
			RedisHashCommands hashCommands = (RedisHashCommands) Proxy.newProxyInstance(
					StageBoundRedisConnectionFactoryTest.class.getClassLoader(),
					new Class<?>[] { RedisHashCommands.class },
					(proxy, method, args) -> handleHashCommands(proxy, method, args, observation, commands));
			RedisConnection connection = (RedisConnection) Proxy.newProxyInstance(
					StageBoundRedisConnectionFactoryTest.class.getClassLoader(),
					new Class<?>[] { RedisConnection.class },
					(proxy, method, args) -> handleConnection(proxy, method, args, observation, commands, keyCommands,
							hashCommands));
			RedisClusterConnection cluster = (RedisClusterConnection) Proxy.newProxyInstance(
					StageBoundRedisConnectionFactoryTest.class.getClassLoader(),
					new Class<?>[] { RedisClusterConnection.class },
					(proxy, method, args) -> handleCluster(proxy, method, args, observation, commands, keyCommands,
							hashCommands));
			this.factory = mock(RedisConnectionFactory.class);
			when(this.factory.getConnection()).thenReturn(connection);
			when(this.factory.getClusterConnection()).thenReturn(cluster);
			when(this.factory.getConvertPipelineAndTxResults()).thenReturn(true);
		}

		@SuppressWarnings("unchecked")
		private static void emit(CommandObservation observation,
				Map<CommandType, RedisCommand<Object, Object, Object>> commands, CommandType type) {
			RedisCommand<Object, Object, Object> command = commands.computeIfAbsent(type, key -> {
				RedisCommand<Object, Object, Object> mocked = mock(RedisCommand.class);
				when(mocked.getType()).thenReturn(key);
				return mocked;
			});
			CommandStartedEvent started = new CommandStartedEvent(command, System.currentTimeMillis());
			observation.commandStarted(started);
			observation.commandSucceeded(new CommandSucceededEvent(command, started.getContext(), 0L, 0L));
		}

		private static Object handleConnection(Object proxy, Method method, Object[] args, CommandObservation observation,
				Map<CommandType, RedisCommand<Object, Object, Object>> commands, RedisKeyCommands keyCommands,
				RedisHashCommands hashCommands) {
			return switch (method.getName()) {
				case "get" -> {
					emit(observation, commands, CommandType.GET);
					yield bytes("v");
				}
				case "ping" -> {
					emit(observation, commands, CommandType.PING);
					yield "PONG";
				}
				case "keyCommands" -> keyCommands;
				case "hashCommands" -> hashCommands;
				case "equals" -> proxy == args[0];
				case "hashCode" -> System.identityHashCode(proxy);
				case "toString" -> "fake-connection";
				default -> defaultValue(method.getReturnType());
			};
		}

		private static Object handleCluster(Object proxy, Method method, Object[] args, CommandObservation observation,
				Map<CommandType, RedisCommand<Object, Object, Object>> commands, RedisKeyCommands keyCommands,
				RedisHashCommands hashCommands) {
			if ("equals".equals(method.getName())) {
				return proxy == args[0];
			}
			if ("hashCode".equals(method.getName())) {
				return System.identityHashCode(proxy);
			}
			if ("toString".equals(method.getName())) {
				return "fake-cluster";
			}
			return handleConnection(proxy, method, args, observation, commands, keyCommands, hashCommands);
		}

		private static Object handleKeyCommands(Object proxy, Method method, Object[] args, Cursor<byte[]> cursor) {
			if ("scan".equals(method.getName())) {
				return cursor;
			}
			if ("equals".equals(method.getName())) {
				return proxy == args[0];
			}
			if ("hashCode".equals(method.getName())) {
				return System.identityHashCode(proxy);
			}
			if ("toString".equals(method.getName())) {
				return "fake-key-commands";
			}
			return defaultValue(method.getReturnType());
		}

		private static Object handleCursor(Object proxy, Method method, Object[] args, CommandObservation observation,
				Map<CommandType, RedisCommand<Object, Object, Object>> commands, AtomicBoolean open,
				AtomicInteger remaining, AtomicInteger closeCalls) {
			return switch (method.getName()) {
				case "hasNext" -> {
					emit(observation, commands, CommandType.SCAN);
					yield remaining.getAndSet(0) > 0;
				}
				case "next" -> bytes("k");
				case "close" -> {
					closeCalls.incrementAndGet();
					open.set(false);
					yield null;
				}
				case "isClosed" -> !open.get();
				case "equals" -> proxy == args[0];
				case "hashCode" -> System.identityHashCode(proxy);
				case "toString" -> "fake-cursor";
				default -> defaultValue(method.getReturnType());
			};
		}

		private static Object handleHashCommands(Object proxy, Method method, Object[] args,
				CommandObservation observation, Map<CommandType, RedisCommand<Object, Object, Object>> commands) {
			if ("hGet".equalsIgnoreCase(method.getName())) {
				emit(observation, commands, CommandType.HGET);
				return bytes("v");
			}
			if ("equals".equals(method.getName())) {
				return proxy == args[0];
			}
			if ("hashCode".equals(method.getName())) {
				return System.identityHashCode(proxy);
			}
			if ("toString".equals(method.getName())) {
				return "fake-hash-commands";
			}
			return defaultValue(method.getReturnType());
		}

		private static Object defaultValue(Class<?> type) {
			if (type == boolean.class) {
				return false;
			}
			if (type == int.class) {
				return 0;
			}
			if (type == long.class) {
				return 0L;
			}
			if (type == void.class) {
				return null;
			}
			return null;
		}
	}

}
