package com.example.configmgr.perf.production;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;

/** A transport proxy that fails selected real commands once; production classes and scripts stay unchanged. */
final class FaultInjectingConnectionFactory extends LettuceConnectionFactory {

	private record Rule(String operation, String keyPart, java.util.concurrent.atomic.AtomicInteger evalMatches,
			CommandObservation.ExpectedFault expected) {

		boolean matches(String method, String commandText, Object[] args) {
			if (!this.keyPart.isBlank() && !commandText.contains(this.keyPart)) {
				return false;
			}
			String operation = this.operation.toLowerCase(Locale.ROOT);
			if (method.contains("eval")) {
				int expectedKeys = expectedKeys();
				if (expectedKeys < 0) {
					return "eval".equals(operation) || commandText.toLowerCase(Locale.ROOT).contains(operation);
				}
				return numKeys(args) == expectedKeys && this.evalMatches.incrementAndGet() == evalOrdinal();
			}
			return method.contains(operation) || commandText.toLowerCase(Locale.ROOT).contains(operation);
		}

		private int evalOrdinal() {
			return "staging_discard".equals(this.operation) ? 2 : 1;
		}

		private int expectedKeys() {
			return switch (this.operation) {
				case "hdel", "zrem", "lpush", "pexpire" -> 1;
				case "staging_discard" -> 2;
				case "rpush", "sadd" -> 2;
				case "rename", "memory_clear" -> 3;
				case "cas", "ai_frame_append" -> 5;
				default -> -1;
			};
		}

		private static int numKeys(Object[] args) {
			if (args != null) {
				for (Object arg : args) {
					if (arg instanceof Number number) {
						return number.intValue();
					}
				}
			}
			return -2;
		}

		String evidence() {
			return this.operation + " " + this.keyPart;
		}
	}

	private final RedisConnectionFactory delegate;

	private final CommandObservation observation;

	private final Queue<Rule> rules = new ConcurrentLinkedQueue<>();

	FaultInjectingConnectionFactory(RedisConnectionFactory delegate, CommandObservation observation) {
		this.delegate = delegate;
		this.observation = observation;
	}

	void failNext(String operation, String keyPart) {
		String normalizedKey = keyPart == null ? "" : keyPart;
		CommandObservation.ExpectedFault expected = this.observation.expectFault("fault_injection", operation,
				normalizedKey);
		this.rules.add(new Rule(operation.toLowerCase(Locale.ROOT), normalizedKey,
				new java.util.concurrent.atomic.AtomicInteger(), expected));
	}

	void clear() {
		this.rules.clear();
	}

	List<String> pendingRules() {
		return this.rules.stream().map(Rule::evidence).toList();
	}

	@Override
	public RedisConnection getConnection() {
		RedisConnection connection = this.delegate.getConnection();
		if (connection instanceof RedisClusterConnection cluster) {
			return proxy(RedisClusterConnection.class, cluster);
		}
		return proxy(RedisConnection.class, connection);
	}

	@Override
	public RedisClusterConnection getClusterConnection() {
		return proxy(RedisClusterConnection.class, this.delegate.getClusterConnection());
	}

	@Override
	public RedisSentinelConnection getSentinelConnection() {
		return this.delegate.getSentinelConnection();
	}

	@Override
	public boolean getConvertPipelineAndTxResults() {
		return this.delegate.getConvertPipelineAndTxResults();
	}

	@Override
	public DataAccessException translateExceptionIfPossible(RuntimeException ex) {
		return this.delegate.translateExceptionIfPossible(ex);
	}

	private <T> T proxy(Class<T> type, T connection) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
				(proxy, method, args) -> invoke(connection, method, args)));
	}

	private Object invoke(Object connection, Method method, Object[] args) throws Throwable {
		long startNanos = System.nanoTime();
		String methodName = method.getName().toLowerCase(Locale.ROOT);
		String commandText = commandText(args);
		for (Rule rule : this.rules) {
			if (rule.matches(methodName, commandText, args) && this.rules.remove(rule)) {
				this.observation.recordExpectedFault(rule.expected, rule.operation, startNanos);
				throw new IllegalStateException("PERF_INJECTED " + rule.operation + " " + rule.keyPart);
			}
		}
		try {
			Object result = method.invoke(connection, args);
			return wrapResult(result, method.getReturnType());
		}
		catch (InvocationTargetException ex) {
			throw ex.getCause();
		}
	}

	private Object wrapResult(Object result, Class<?> declaredType) {
		if (result == null) {
			return null;
		}
		boolean cursor = result instanceof Cursor<?>;
		boolean redisApi = declaredType.isInterface()
				&& declaredType.getName().startsWith("org.springframework.data.redis.connection.");
		if (!cursor && !redisApi) {
			return result;
		}
		Class<?> declared = cursor ? Cursor.class : declaredType;
		Set<Class<?>> interfaces = new LinkedHashSet<>();
		addInterfaces(declared, interfaces);
		addClassInterfaces(result.getClass(), interfaces);
		interfaces.removeIf(type -> !type.isInterface() || !java.lang.reflect.Modifier.isPublic(type.getModifiers()));
		if (interfaces.isEmpty()) {
			return result;
		}
		Class<?>[] array = interfaces.toArray(new Class<?>[0]);
		return Proxy.newProxyInstance(declared.getClassLoader(), array,
				(proxy, nestedMethod, nestedArgs) -> invoke(result, nestedMethod, nestedArgs));
	}

	private static void addInterfaces(Class<?> type, Set<Class<?>> out) {
		if (type == null || !type.isInterface()) {
			return;
		}
		if (type.getName().startsWith("org.springframework.data.redis.") || type.getName().startsWith("java.io.")
				|| type.getName().startsWith("java.lang.") || type.getName().startsWith("java.util.")) {
			out.add(type);
		}
		for (Class<?> parent : type.getInterfaces()) {
			addInterfaces(parent, out);
		}
	}

	private static void addClassInterfaces(Class<?> type, Set<Class<?>> out) {
		if (type == null) {
			return;
		}
		for (Class<?> iface : type.getInterfaces()) {
			addInterfaces(iface, out);
		}
		addClassInterfaces(type.getSuperclass(), out);
	}

	private static String commandText(Object[] args) {
		if (args == null) {
			return "";
		}
		StringBuilder out = new StringBuilder();
		for (Object arg : args) {
			append(out, arg);
		}
		return out.toString();
	}

	private static void append(StringBuilder out, Object value) {
		if (value == null) {
			return;
		}
		if (value instanceof byte[] bytes) {
			out.append(' ').append(new String(bytes, StandardCharsets.UTF_8));
			return;
		}
		if (value instanceof byte[][] many) {
			for (byte[] item : many) {
				append(out, item);
			}
			return;
		}
		if (value instanceof Collection<?> collection) {
			for (Object item : collection) {
				append(out, item);
			}
			return;
		}
		if (value.getClass().isArray()) {
			int length = java.lang.reflect.Array.getLength(value);
			for (int i = 0; i < length; i++) {
				append(out, java.lang.reflect.Array.get(value, i));
			}
			return;
		}
		out.append(' ').append(value);
	}

}
