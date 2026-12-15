package com.example.configmgr.perf.production;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.Set;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;

/**
 * Binds Redis connection proxies to the active scenario lifecycle so production-owned worker threads
 * inherit scenario-level observation context without modifying production code.
 */
final class StageBoundRedisConnectionFactory extends LettuceConnectionFactory {

	private final RedisConnectionFactory delegate;

	private final CommandObservation observation;

	StageBoundRedisConnectionFactory(RedisConnectionFactory delegate, CommandObservation observation) {
		this.delegate = delegate;
		this.observation = observation;
	}

	RedisConnectionFactory around(RedisConnectionFactory wrappedDelegate) {
		return new StageBoundRedisConnectionFactory(wrappedDelegate, this.observation);
	}

	@Override
	public RedisConnection getConnection() {
		RedisConnection connection = this.delegate.getConnection();
		return wrapConnection(connection, RedisConnection.class, captureBinding());
	}

	@Override
	public RedisClusterConnection getClusterConnection() {
		RedisClusterConnection connection = this.delegate.getClusterConnection();
		return wrapConnection(connection, RedisClusterConnection.class, captureBinding());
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

	private CommandObservation.StageContext captureBinding() {
		CommandObservation.StageContext active = this.observation.activeScenarioContext();
		return active != null ? active : this.observation.currentContext();
	}

	@SuppressWarnings("unchecked")
	private <T> T wrapConnection(T target, Class<T> declaredType, CommandObservation.StageContext binding) {
		if (target == null) {
			return null;
		}
		Class<?>[] interfaces = interfacesFor(declaredType, target);
		return (T) Proxy.newProxyInstance(StageBoundRedisConnectionFactory.class.getClassLoader(), interfaces,
				(proxy, method, args) -> invoke(proxy, target, method, args, binding));
	}

	private Object invoke(Object proxy, Object target, Method method, Object[] args,
			CommandObservation.StageContext binding) throws Throwable {
		if (method.getDeclaringClass() == Object.class) {
			return invokeObject(proxy, target, method, args);
		}
		String command = method.getName();
		boolean nonCommand = isLifecycleMethod(command);
		Object result;
		if (binding == null) {
			result = invokeTarget(proxy, target, method, args);
		}
		else {
			result = this.observation.invokeConnection(binding, command, !nonCommand,
					() -> invokeTarget(proxy, target, method, args));
		}
		return wrapResult(result, method.getReturnType(), binding);
	}

	private static boolean isLifecycleMethod(String command) {
		return "close".equals(command) || "isClosed".equals(command) || "getNativeConnection".equals(command);
	}

	private static Object invokeObject(Object proxy, Object target, Method method, Object[] args) throws Throwable {
		return switch (method.getName()) {
			case "equals" -> proxy == args[0];
			case "hashCode" -> System.identityHashCode(proxy);
			case "toString" -> "StageBoundRedis[" + target + "]";
			default -> method.invoke(target, args);
		};
	}

	private static Object invokeTarget(Object proxy, Object target, Method method, Object[] args) throws Throwable {
		if (method.isDefault() && !Proxy.isProxyClass(target.getClass())) {
			return InvocationHandler.invokeDefault(proxy, method, args);
		}
		try {
			return method.invoke(target, args);
		}
		catch (InvocationTargetException ex) {
			throw ex.getCause();
		}
	}

	private Object wrapResult(Object result, Class<?> declaredType, CommandObservation.StageContext binding) {
		if (result == null) {
			return null;
		}
		boolean cursor = result instanceof Cursor<?>;
		boolean redisConnectionApi = declaredType.isInterface()
				&& declaredType.getName().startsWith("org.springframework.data.redis.connection.");
		if (!cursor && !redisConnectionApi) {
			return result;
		}
		Class<?> declared = cursor ? Cursor.class : declaredType;
		Class<?>[] interfaces = interfacesFor(declared, result);
		return Proxy.newProxyInstance(StageBoundRedisConnectionFactory.class.getClassLoader(), interfaces,
				(proxy, method, args) -> invoke(proxy, result, method, args, binding));
	}

	private static Class<?>[] interfacesFor(Class<?> declaredType, Object target) {
		Set<Class<?>> interfaces = new LinkedHashSet<>();
		addInterfaceHierarchy(declaredType, interfaces);
		if (target != null) {
			addClassInterfaces(target.getClass(), interfaces);
		}
		interfaces.removeIf(type -> !type.isInterface() || !Modifier.isPublic(type.getModifiers()));
		if (interfaces.isEmpty()) {
			interfaces.add(declaredType);
		}
		return interfaces.toArray(new Class<?>[0]);
	}

	private static void addInterfaceHierarchy(Class<?> type, Set<Class<?>> out) {
		if (type == null || !type.isInterface()) {
			return;
		}
		if (type.getName().startsWith("org.springframework.data.redis.") || type.getName().startsWith("java.io.")
				|| type.getName().startsWith("java.lang.") || type.getName().startsWith("java.util.")) {
			out.add(type);
		}
		for (Class<?> parent : type.getInterfaces()) {
			addInterfaceHierarchy(parent, out);
		}
	}

	private static void addClassInterfaces(Class<?> type, Set<Class<?>> out) {
		if (type == null) {
			return;
		}
		for (Class<?> iface : type.getInterfaces()) {
			addInterfaceHierarchy(iface, out);
		}
		addClassInterfaces(type.getSuperclass(), out);
	}

}
