package com.example.configmgr.ai.session;

import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisClusterNode;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.connection.ReturnType;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockito.invocation.InvocationOnMock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.nio.charset.StandardCharsets;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话销毁用例的进程内 Redis 替身（只建模产品代码实际发出的命令）。
 *
 * <p>为什么不直接用 {@code mock(StringRedisTemplate.class)}：销毁编排要跨
 * SET / HASH / LIST / DEL / SCAN 多类命令维护<b>跨命令的状态</b>（先枚举、再删除），
 * 逐调用打桩会把用例写成"我的假设"而不是"存储语义"。
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
final class PurgeFakeRedis {

	final Map<String, String> strings = new ConcurrentHashMap<>();

	final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();

	final Map<String, List<String>> lists = new ConcurrentHashMap<>();

	final Map<String, Set<String>> sets = new ConcurrentHashMap<>();

	/** ZSET 面（due 发现面 / run 索引 / recovery 索引）。member → score。 */
	final Map<String, Map<String, Double>> zsets = new ConcurrentHashMap<>();

	/** 模拟 due 到期分写入失败（{@code ZADD} 抛错）。 */
	volatile boolean failDueSchedule;

	final Map<String, Duration> ttls = new ConcurrentHashMap<>();

	/** 被删除过的键（按调用顺序；用于断言"只删了该删的"）。 */
	final List<String> deleted = new ArrayList<>();

	volatile boolean failDelete;

	/**
	 * 只让<b>包含该子串</b>的键 DEL 失败（{@code null} = 关闭）。
	 *
	 * <p>为什么不只用 {@link #failDelete}：整面失败会让"按 run 删 14 键"先抛错，
	 * 后续的观测键删除根本走不到 —— 那样就测不到"某个具体键删不掉"这条可重试语义。
	 */
	volatile String failDeleteContaining;

	volatile boolean failScan;

	/** 模拟会话销毁的 {@code SSCAN}（session→runs 有界枚举）失败。 */
	volatile boolean failSetScan;

	/** 原生按 key 路由 SSCAN 可编程分页：key -> 每页成员列表（按 cursor 请求的下标取页）。 */
	final Map<String, List<List<String>>> setScanPages = new ConcurrentHashMap<>();

	/** 原生 SSCAN 观测：请求 key / cursor / 次数。 */
	final List<String> nativeSetScanKeys = new CopyOnWriteArrayList<>();

	final List<String> nativeSetScanCursors = new CopyOnWriteArrayList<>();

	final AtomicInteger nativeSetScanCalls = new AtomicInteger();

	/** 非 null = 原生 SSCAN 同步抛该异常。 */
	volatile RuntimeException failNativeSetScan;

	/** true = 原生 SSCAN 返回已失败 future。 */
	volatile boolean nativeSetScanAsyncFailure;

	/** true = 原生 SSCAN 返回 null 页（非法页）。 */
	volatile boolean nativeSetScanReturnsNullPage;

	/** 非 null = 下一页游标强制改写为该值（非法游标注入）。 */
	volatile String nativeSetScanCursorOverride;

	/** true = 原生 SSCAN 返回未完成 future，等待预算耗尽后取消。 */
	volatile boolean hangNativeSetScan;

	/** 最近一次挂起/异步 future（超时取消断言用）。 */
	volatile RedisFuture<ValueScanCursor<byte[]>> lastNativeSetScanFuture;

	volatile CompletableFuture<ValueScanCursor<byte[]>> lastNativeSetScanCompletable;

	/** 模拟会话销毁的 {@code ZSCAN}（session:active 有界枚举）失败。 */
	volatile boolean failZsetScan;

	/** 模拟 session:active 的 {@code ZSCAN} 返回 null 游标。 */
	volatile boolean nullZsetScanCursor;

	/** 模拟判活读（{@code HASKEY}）失败：删后复核"读不出来"不得当成已删净。 */
	volatile boolean failHasKey;

	final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	final RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);

	final RedisConnection standaloneConnection = mock(RedisConnection.class);

	final RedisKeyCommands keyCommands = mock(RedisKeyCommands.class);

	final RedisClusterConnection clusterConnection = mock(RedisClusterConnection.class);

	/** cluster 模式 = factory 返回 RedisClusterConnection；默认 standalone。 */
	volatile boolean clusterMode;

	/** cluster masters（顺序即扫描顺序）。 */
	final List<RedisClusterNode> clusterMasters = new CopyOnWriteArrayList<>();

	/** 每个 master 的键（模拟 Cluster 分片；未分配的键不会被该节点扫到）。 */
	final Map<RedisClusterNode, Set<String>> clusterNodeKeys = new java.util.IdentityHashMap<>();

	/** 观测：连接/cursor 是否被关闭。 */
	final AtomicInteger standaloneConnectionCloses = new AtomicInteger();

	final AtomicInteger clusterConnectionCloses = new AtomicInteger();

	final List<RedisClusterNode> closedNodeCursors = new CopyOnWriteArrayList<>();

	volatile int standaloneCursorCloses;

	volatile Runnable beforeHasNext;

	private final Map<String, AtomicInteger> stringReadCounts = new ConcurrentHashMap<>();

	/** 在指定 key 的第 N 次 GET 前执行测试回调（N 从 1 开始）。 */
	volatile BiConsumer<String, Integer> beforeStringRead;

	final AtomicInteger hasNextCalls = new AtomicInteger();

	final List<String> standaloneScanDuplicates = new CopyOnWriteArrayList<>();

	/** 指定该 master 扫描抛错（模拟单节点失败）。 */
	volatile RedisClusterNode failNode;

	private final ValueOperations<String, String> values = mock(ValueOperations.class);

	private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

	final SetOperations<String, String> setOps = mock(SetOperations.class);

	private final ListOperations<String, String> listOps = mock(ListOperations.class);

	private final ZSetOperations<String, String> zsetOps = mock(ZSetOperations.class);

	private final ObjectMapper json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	/** pipeline 内命令的回包（{@code executePipelined} 每次调用前清空）。 */
	private final List<Object> pipelineResults = new ArrayList<>();

	private final RedisConnection pipelineConnection = mock(RedisConnection.class);

	private final RedisClusterAsyncCommands<byte[], byte[]> nativeAsync = mock(RedisClusterAsyncCommands.class);

	PurgeFakeRedis() {
		when(this.redis.opsForValue()).thenReturn(this.values);
		when(this.redis.opsForHash()).thenReturn(this.hashOps);
		when(this.redis.opsForSet()).thenReturn(this.setOps);
		when(this.redis.opsForList()).thenReturn(this.listOps);
		when(this.redis.opsForZSet()).thenReturn(this.zsetOps);
		installZSetOps();
		installPipelines();

		when(this.values.get(anyString())).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			int read = this.stringReadCounts.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
			if (this.beforeStringRead != null) {
				this.beforeStringRead.accept(key, read);
			}
			return this.strings.get(key);
		});
		doAnswer(invocation -> {
			this.strings.put(invocation.getArgument(0), invocation.getArgument(1));
			Duration ttl = invocation.getArgument(2);
			if (ttl != null) {
				this.ttls.put(invocation.getArgument(0), ttl);
			}
			return null;
		}).when(this.values).set(anyString(), anyString(), any(Duration.class));
		when(this.values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			if (this.strings.containsKey(key)) {
				return false;
			}
			this.strings.put(key, invocation.getArgument(1));
			return true;
		});
		doAnswer(invocation -> {
			this.strings.put(invocation.getArgument(0), invocation.getArgument(1));
			return null;
		}).when(this.values).set(anyString(), anyString());

		when(this.hashOps.entries(anyString())).thenAnswer(invocation -> {
			Map<String, String> table = this.hashes.get(invocation.getArgument(0));
			return table == null ? Map.of() : new LinkedHashMap<Object, Object>(table);
		});
		when(this.hashOps.get(anyString(), any())).thenAnswer(invocation -> {
			Map<String, String> table = this.hashes.get(invocation.getArgument(0));
			return table == null ? null : table.get(String.valueOf((Object) invocation.getArgument(1)));
		});
		doAnswer(invocation -> {
			this.hashes.computeIfAbsent(invocation.getArgument(0), ignored -> new ConcurrentHashMap<>())
				.put(String.valueOf((Object) invocation.getArgument(1)), String.valueOf((Object) invocation.getArgument(2)));
			return null;
		}).when(this.hashOps).put(anyString(), any(), any());
		when(this.hashOps.putIfAbsent(anyString(), any(), any())).thenAnswer(invocation -> {
			Map<String, String> table = this.hashes.computeIfAbsent(invocation.getArgument(0),
					ignored -> new ConcurrentHashMap<>());
			return table.putIfAbsent(String.valueOf((Object) invocation.getArgument(1)),
					String.valueOf((Object) invocation.getArgument(2))) == null;
		});

		when(this.listOps.range(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
			List<String> list = this.lists.get(invocation.getArgument(0));
			if (list == null || list.isEmpty()) {
				return List.of();
			}
			long start = invocation.getArgument(1);
			long stop = invocation.getArgument(2);
			synchronized (list) {
				int size = list.size();
				int from = (int) (start < 0 ? Math.max(0, size + start) : Math.min(start, size));
				int to = (int) (stop < 0 ? size + stop : Math.min(stop, size - 1));
				if (from > to || from >= size) {
					return List.of();
				}
				return new ArrayList<>(list.subList(from, to + 1));
			}
		});
		when(this.listOps.rightPush(anyString(), anyString())).thenAnswer(invocation -> {
			List<String> list = this.lists.computeIfAbsent(invocation.getArgument(0),
					ignored -> java.util.Collections.synchronizedList(new ArrayList<>()));
			list.add(invocation.getArgument(1));
			return (long) list.size();
		});
		when(this.listOps.leftPush(anyString(), anyString())).thenAnswer(invocation -> {
			List<String> list = this.lists.computeIfAbsent(invocation.getArgument(0),
					ignored -> java.util.Collections.synchronizedList(new ArrayList<>()));
			list.add(0, invocation.getArgument(1));
			return (long) list.size();
		});
		when(this.listOps.remove(anyString(), anyLong(), any())).thenAnswer(invocation -> {
			List<String> list = this.lists.get(invocation.getArgument(0));
			if (list == null) {
				return 0L;
			}
			long count = invocation.getArgument(1);
			String value = String.valueOf((Object) invocation.getArgument(2));
			synchronized (list) {
				long removed = 0L;
				if (count == 0L) {
					while (list.remove(value)) {
						removed++;
					}
				}
				else if (count > 0L) {
					Iterator<String> iterator = list.iterator();
					while (iterator.hasNext() && removed < count) {
						if (value.equals(iterator.next())) {
							iterator.remove();
							removed++;
						}
					}
				}
				else {
					java.util.Collections.reverse(list);
					Iterator<String> iterator = list.iterator();
					while (iterator.hasNext() && removed < -count) {
						if (value.equals(iterator.next())) {
							iterator.remove();
							removed++;
						}
					}
					java.util.Collections.reverse(list);
				}
				return removed;
			}
		});
		doAnswer(invocation -> {
			List<String> list = this.lists.get(invocation.getArgument(0));
			if (list == null) {
				return null;
			}
			long start = invocation.getArgument(1);
			long stop = invocation.getArgument(2);
			synchronized (list) {
				int size = list.size();
				int from = (int) (start < 0 ? Math.max(0, size + start) : Math.min(start, size));
				int to = (int) (stop < 0 ? size + stop : Math.min(stop, size - 1));
				List<String> kept = from > to || from >= size ? new ArrayList<>()
						: new ArrayList<>(list.subList(from, to + 1));
				list.clear();
				list.addAll(kept);
			}
			return null;
		}).when(this.listOps).trim(anyString(), anyLong(), anyLong());
		when(this.listOps.size(anyString())).thenAnswer(invocation -> {
			List<String> list = this.lists.get(invocation.getArgument(0));
			return list == null ? 0L : (long) list.size();
		});

		when(this.setOps.members(anyString())).thenAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			return members == null ? Set.of() : new LinkedHashSet<>(members);
		});
		when(this.setOps.scan(anyString(), any(ScanOptions.class))).thenAnswer(invocation -> {
			if (this.failSetScan) {
				throw new IllegalStateException("模拟 SET SCAN 失败");
			}
			Set<String> members = this.sets.get(invocation.getArgument(0));
			return new ListCursor<>(members == null ? List.of() : new ArrayList<>(members));
		});
		when(this.setOps.isMember(anyString(), (Object) any())).thenAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			return members != null && members.contains(String.valueOf((Object) invocation.getArgument(1)));
		});
		doAnswer(invocation -> {
			Set<String> members = this.sets.computeIfAbsent(invocation.getArgument(0),
					ignored -> ConcurrentHashMap.newKeySet());
			long added = 0L;
			for (Object value : tail(invocation.getArguments(), 1)) {
				if (members.add(String.valueOf(value))) {
					added++;
				}
			}
			return added;
		}).when(this.setOps).add(anyString(), any(String[].class));
		doAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			if (members == null) {
				return 0L;
			}
			long removed = 0L;
			for (Object value : tail(invocation.getArguments(), 1)) {
				if (members.remove(String.valueOf(value))) {
					removed++;
				}
			}
			if (members.isEmpty()) {
				this.sets.remove(invocation.getArgument(0));
			}
			return removed;
		}).when(this.setOps).remove(anyString(), any(Object[].class));

		when(this.redis.hasKey(anyString())).thenAnswer(invocation -> {
			if (this.failHasKey) {
				throw new IllegalStateException("模拟 HASKEY 判活失败");
			}
			String key = invocation.getArgument(0);
			return this.strings.containsKey(key) || this.hashes.containsKey(key) || this.lists.containsKey(key)
					|| this.sets.containsKey(key) || this.zsets.containsKey(key);
		});
		when(this.redis.type(anyString())).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			if (this.strings.containsKey(key)) {
				return DataType.STRING;
			}
			if (this.hashes.containsKey(key)) {
				return DataType.HASH;
			}
			if (this.lists.containsKey(key)) {
				return DataType.LIST;
			}
			if (this.sets.containsKey(key)) {
				return DataType.SET;
			}
			if (this.zsets.containsKey(key)) {
				return DataType.ZSET;
			}
			return DataType.NONE;
		});
		when(this.nativeAsync.del(any(byte[].class))).thenAnswer(invocation -> {
			RedisFuture<Long> future = mock(RedisFuture.class);
			long deleted = Boolean.TRUE.equals(remove(text(invocation.getArgument(0)))) ? 1L : 0L;
			when(future.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(deleted));
			return future;
		});
		when(this.redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation -> {
			this.ttls.put(invocation.getArgument(0), invocation.getArgument(1));
			return true;
		});
		when(this.redis.delete(anyString())).thenAnswer(invocation -> {
			if (this.failDelete) {
				throw new IllegalStateException("模拟 DEL 失败");
			}
			return remove(invocation.getArgument(0));
		});
		when(this.redis.delete(anyCollection())).thenAnswer(invocation -> {
			if (this.failDelete) {
				throw new IllegalStateException("模拟 DEL 失败");
			}
			long removed = 0L;
			for (Object key : (Collection<?>) invocation.getArgument(0)) {
				if (Boolean.TRUE.equals(remove(String.valueOf(key)))) {
					removed++;
				}
			}
			return removed;
		});
		// Cluster-safe scanner 的真实调用路径：StringRedisTemplate -> ConnectionFactory -> Connection。
		// 不再为 template.scan 打桩（生产已禁止该调用；替身也不应替它自证）。
		when(this.redis.getConnectionFactory()).thenReturn(this.connectionFactory);
		when(this.connectionFactory.getConnection()).thenAnswer(invocation -> this.clusterMode
				? this.clusterConnection : this.standaloneConnection);
		doAnswer(invocation -> {
			this.standaloneConnectionCloses.incrementAndGet();
			return null;
		}).when(this.standaloneConnection).close();
		doAnswer(invocation -> {
			this.clusterConnectionCloses.incrementAndGet();
			return null;
		}).when(this.clusterConnection).close();
		when(this.standaloneConnection.keyCommands()).thenReturn(this.keyCommands);
		when(this.keyCommands.scan(any(ScanOptions.class))).thenAnswer(invocation -> {
			if (this.failScan) {
				throw new IllegalStateException("模拟 SCAN 失败");
			}
			ScanOptions options = invocation.getArgument(0);
			List<String> source = new ArrayList<>(allKeys());
			source.addAll(this.standaloneScanDuplicates);
			return cursorMatching(options == null ? null : options.getPattern(), source, () -> {
				this.standaloneCursorCloses++;
			});
		});
		when(this.clusterConnection.clusterGetNodes()).thenReturn(this.clusterMasters);
		when(this.clusterConnection.scan(any(RedisClusterNode.class), any(ScanOptions.class))).thenAnswer(invocation -> {
			RedisClusterNode node = invocation.getArgument(0);
			if (this.failScan || node == this.failNode) {
				throw new IllegalStateException("模拟 master SCAN 失败");
			}
			ScanOptions options = invocation.getArgument(1);
			Set<String> source = this.clusterNodeKeys.getOrDefault(node, Set.of());
			return cursorMatching(options == null ? null : options.getPattern(), source, () -> {
				this.closedNodeCursors.add(node);
			});
		});
		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
			RedisScript<?> script = invocation.getArgument(0);
			List<?> keys = invocation.getArgument(1);
			Object[] raw = invocation.getArguments();
			Object[] args = new Object[Math.max(0, raw.length - 2)];
			for (int i = 2; i < raw.length; i++) {
				args[i - 2] = raw[i];
			}
			String body = script.getScriptAsString();
			String key = String.valueOf(keys.get(0));
			if (body.contains("EXPORT_DRAFT_DELETE_CONFIRMED")) {
				String confirmedKey = String.valueOf(keys.get(0));
				String latestKey = String.valueOf(keys.get(1));
				Object[] scriptArgs = tail(raw, 2);
				String ownerRunId = String.valueOf(scriptArgs[0]);
				String ownerToolCallId = String.valueOf(scriptArgs[1]);
				long removed = 0L;
				String latestRaw = this.strings.get(latestKey);
				if (latestRaw != null) {
					try {
						Map<String, Object> latest = this.json.readValue(latestRaw, Map.class);
						if (ownerRunId.equals(String.valueOf(latest.get("ownerRunId")))
								&& ownerToolCallId.equals(String.valueOf(latest.get("ownerToolCallId")))) {
							if (Boolean.TRUE.equals(remove(latestKey))) {
								removed = 1L;
							}
						}
					}
					catch (Exception unreadable) {
						// 不可解析的 latest 保留，不误删。
					}
				}
				remove(confirmedKey);
				return removed;
			}
			if (body.contains("PURGE_PENDING_REGISTER")) {
				String current = this.strings.get(key);
				if (current != null) {
					return current;
				}
				this.strings.put(key, String.valueOf(args[0]));
				return String.valueOf(args[0]);
			}
			if (body.contains("PURGE_PENDING_CAS_SET")) {
				String current = this.strings.get(key);
				if (current == null || !current.contains(String.valueOf(args[0]))) {
					return 0L;
				}
				this.strings.put(key, String.valueOf(args[1]));
				return 1L;
			}
			if (body.contains("PURGE_PENDING_CAS_DEL")) {
				String current = this.strings.get(key);
				if (current == null || !current.contains(String.valueOf(args[0]))) {
					return 0L;
				}
				return Boolean.TRUE.equals(remove(key)) ? 1L : 0L;
			}
			if (body.contains("PURGE_GUARD_RETAIN")) {
				String current = this.strings.get(key);
				if (current != null && !current.startsWith(String.valueOf(args[0]))) {
					return 0L;
				}
				this.strings.put(key, String.valueOf(args[1]));
				Duration ttl = Duration.ofMillis(Long.parseLong(String.valueOf(args[2])));
				this.ttls.put(key, ttl);
				return 1L;
			}
			if (body.contains("PURGE_GUARD_DISARM")) {
				String current = this.strings.get(key);
				if (current != null && current.startsWith(String.valueOf(args[0]))) {
					return Boolean.TRUE.equals(remove(key)) ? 1L : 0L;
				}
				return 0L;
			}
			if (body.contains("MEMORY_CLEAR")) {
				// 清空记忆：DEL 数据键 + 推进代次 + 推进版本 + 续 TTL（三个键同 hash tag）。
				long ttlMillis = Long.parseLong(String.valueOf(args[0]));
				String dataKey = String.valueOf(keys.get(0));
				String versionKey = String.valueOf(keys.get(1));
				String generationKey = String.valueOf(keys.get(2));
				remove(dataKey);
				this.strings.put(generationKey,
						Long.toString(Long.parseLong(this.strings.getOrDefault(generationKey, "0")) + 1L));
				this.strings.put(versionKey,
						Long.toString(Long.parseLong(this.strings.getOrDefault(versionKey, "0")) + 1L));
				if (ttlMillis > 0L) {
					this.ttls.put(versionKey, Duration.ofMillis(ttlMillis));
					this.ttls.put(generationKey, Duration.ofMillis(ttlMillis));
				}
				return 1L;
			}
			if (body.contains("ATTACHMENT_INDEX_ADD")) {
				Set<String> members = this.sets.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
				members.add(String.valueOf(args[0]));
				this.ttls.put(key, Duration.ofMillis(Long.parseLong(String.valueOf(args[1]))));
				return 1L;
			}
			if (body.contains("PURGE_RETRY_DUE_SCHEDULE")) {
				if (this.failDueSchedule) {
					throw new IllegalStateException("模拟 due 到期分写入失败");
				}
				long score = Long.parseLong(String.valueOf(args[0]));
				zsetAdd(DUE_KEY, String.valueOf(args[1]), score);
				this.ttls.put(DUE_KEY, Duration.ofMillis(Long.parseLong(String.valueOf(args[2]))));
				return 1L;
			}
			if (body.contains("PURGE_PENDING_MANUAL_RESET")) {
				String ledgerRaw = this.strings.get(key);
				if (ledgerRaw == null) {
					return "";
				}
				try {
					Map<String, Object> rec = this.json.readValue(ledgerRaw, Map.class);
					if (!String.valueOf(args[0]).equals(String.valueOf(rec.get("purgeId")))) {
						return "";
					}
					int attempts = rec.get("attempts") instanceof Number number ? number.intValue() : 0;
					if (attempts >= Integer.parseInt(String.valueOf(args[2]))) {
						attempts = 0;
					}
					rec.put("attempts", attempts);
					rec.put("nextAtMs", String.valueOf(args[1]));
					rec.remove("verifyAtMs");
					return writeRecord(key, rec);
				}
				catch (Exception ex) {
					return "";
				}
			}
			if (body.contains("PURGE_PENDING_REPLACE_IF_UNCHANGED")) {
				if (!String.valueOf(args[0]).equals(this.strings.get(key))) {
					return 0L;
				}
				this.strings.put(key, String.valueOf(args[1]));
				return 1L;
			}
			if (body.contains("PURGE_EXECUTION_ACQUIRE")) {
				return executionAcquire(key, String.valueOf(args[0]), String.valueOf(args[1]),
						Long.parseLong(String.valueOf(args[2])), Long.parseLong(String.valueOf(args[3])));
			}
			if (body.contains("PURGE_EXECUTION_SET")) {
				return executionWrite(key, String.valueOf(args[0]), Long.parseLong(String.valueOf(args[1])),
						String.valueOf(args[4]), String.valueOf(args[5]),
						Long.parseLong(String.valueOf(args[3])));
			}
			if (body.contains("PURGE_EXECUTION_RENEW")) {
				return executionRenew(key, String.valueOf(args[0]), Long.parseLong(String.valueOf(args[1])),
						Long.parseLong(String.valueOf(args[3])), Long.parseLong(String.valueOf(args[4])));
			}
			if (body.contains("PURGE_EXECUTION_DEL")) {
				Long deleted = executionDelete(key, String.valueOf(args[0]), Long.parseLong(String.valueOf(args[1])),
						Long.parseLong(String.valueOf(args[3])));
				return deleted;
			}
			throw new IllegalStateException("未建模的脚本：" + body);
		});
	}

	/** 到期 ZSET 键名（与生产同字面）。 */
	static final String DUE_KEY = "ai:purge:retry:due";

	private void installZSetOps() {
		when(this.zsetOps.add(anyString(), anyString(), anyDouble())).thenAnswer(invocation -> zsetAdd(
				invocation.getArgument(0), invocation.getArgument(1),
				((Number) invocation.getArgument(2)).doubleValue()) > 0L);
		when(this.zsetOps.remove(anyString(), any(Object[].class))).thenAnswer(invocation -> {
			Map<String, Double> members = this.zsets.get(invocation.getArgument(0));
			if (members == null) {
				return 0L;
			}
			long removed = 0L;
			for (Object value : tail(invocation.getArguments(), 1)) {
				if (members.remove(String.valueOf(value)) != null) {
					removed++;
				}
			}
			if (members.isEmpty()) {
				this.zsets.remove(invocation.getArgument(0));
			}
			return removed;
		});
		when(this.zsetOps.range(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
			List<String> ordered = orderedMembers(invocation.getArgument(0));
			long start = invocation.getArgument(1);
			long stop = invocation.getArgument(2);
			int size = ordered.size();
			int from = (int) (start < 0 ? Math.max(0, size + start) : Math.min(start, size));
			int to = (int) (stop < 0 ? size + stop : Math.min(stop, size - 1));
			if (from > to || from >= size) {
				return Set.of();
			}
			return new LinkedHashSet<>(ordered.subList(from, to + 1));
		});
		when(this.zsetOps.rangeWithScores(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
			List<String> ordered = orderedMembers(invocation.getArgument(0));
			int size = ordered.size();
			long start = invocation.getArgument(1);
			long stop = invocation.getArgument(2);
			int from = (int) (start < 0 ? Math.max(0, size + start) : Math.min(start, size));
			int to = (int) (stop < 0 ? size + stop : Math.min(stop, size - 1));
			if (from > to || from >= size) {
				return Set.of();
			}
			Map<String, Double> members = this.zsets.get(invocation.getArgument(0));
			Set<ZSetOperations.TypedTuple<String>> out = new LinkedHashSet<>();
			for (String member : ordered.subList(from, to + 1)) {
				out.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(member, members.get(member)));
			}
			return out;
		});
		when(this.zsetOps.rangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer(invocation ->
				rangeByScore(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2),
						Long.MAX_VALUE));
		when(this.zsetOps.rangeByScore(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
			.thenAnswer(invocation -> rangeByScore(invocation.getArgument(0), invocation.getArgument(1),
					invocation.getArgument(2), invocation.getArgument(4)));
		when(this.zsetOps.zCard(anyString())).thenAnswer(invocation -> {
			Map<String, Double> members = this.zsets.get(invocation.getArgument(0));
			return members == null ? 0L : (long) members.size();
		});
		when(this.zsetOps.score(anyString(), any())).thenAnswer(invocation -> {
			Map<String, Double> members = this.zsets.get(invocation.getArgument(0));
			return members == null ? null : members.get(String.valueOf((Object) invocation.getArgument(1)));
		});
		when(this.zsetOps.scan(anyString(), any(ScanOptions.class))).thenAnswer(invocation -> {
			if (this.failZsetScan) {
				throw new IllegalStateException("模拟 ZSET SCAN 失败");
			}
			if (this.nullZsetScanCursor) {
				return null;
			}
			Map<String, Double> members = this.zsets.get(invocation.getArgument(0));
			List<ZSetOperations.TypedTuple<String>> tuples = new ArrayList<>();
			if (members != null) {
				for (Map.Entry<String, Double> entry : members.entrySet()) {
					tuples.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(entry.getKey(),
							entry.getValue()));
				}
			}
			return new ListCursor<>(tuples);
		});
	}

	private Set<String> rangeByScore(String key, double min, double max, long limit) {
		Map<String, Double> members = this.zsets.get(key);
		if (members == null) {
			return Set.of();
		}
		Set<String> out = new LinkedHashSet<>();
		for (Map.Entry<String, Double> entry : members.entrySet()) {
			if (entry.getValue() >= min && entry.getValue() <= max && out.size() < limit) {
				out.add(entry.getKey());
			}
		}
		return out;
	}

	private List<String> orderedMembers(String key) {
		Map<String, Double> members = this.zsets.get(key);
		if (members == null) {
			return List.of();
		}
		return members.entrySet().stream()
			.sorted(Map.Entry.<String, Double>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
			.map(Map.Entry::getKey)
			.toList();
	}

	private long zsetAdd(String key, String member, double score) {
		Map<String, Double> members = this.zsets.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
		Double previous = members.put(member, score);
		return previous == null ? 1L : 0L;
	}

	private void installPipelines() {
		when(this.pipelineConnection.eval(any(byte[].class), any(ReturnType.class), anyInt(),
				any(byte[][].class))).thenAnswer(invocation -> {
					byte[] script = invocation.getArgument(0);
					Object[] raw = invocation.getArguments();
					byte[][] keysAndArgs = new byte[Math.max(0, raw.length - 3)][];
					for (int i = 3; i < raw.length; i++) {
						keysAndArgs[i - 3] = (byte[]) raw[i];
					}
					long value = evalScript(script, keysAndArgs);
					this.pipelineResults.add(value);
					return value;
				});
		when(this.pipelineConnection.zRem(any(byte[].class), any(byte[][].class))).thenAnswer(invocation -> {
			Map<String, Double> members = this.zsets.get(text(invocation.getArgument(0)));
			long removed = 0L;
			if (members != null) {
				for (Object value : tail(invocation.getArguments(), 1)) {
					if (members.remove(text(value)) != null) {
						removed++;
					}
				}
			}
			this.pipelineResults.add(removed);
			return removed;
		});
		when(this.pipelineConnection.sRem(any(byte[].class), any(byte[][].class))).thenAnswer(invocation -> {
			Set<String> members = this.sets.get(text(invocation.getArgument(0)));
			long removed = 0L;
			if (members != null) {
				for (Object value : tail(invocation.getArguments(), 1)) {
					if (members.remove(text(value))) {
						removed++;
					}
				}
			}
			this.pipelineResults.add(removed);
			return removed;
		});
		when(this.redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
			RedisCallback<?> callback = invocation.getArgument(0);
			synchronized (this.pipelineResults) {
				this.pipelineResults.clear();
				callback.doInRedis(this.pipelineConnection);
				return new ArrayList<>(this.pipelineResults);
			}
		});
		when(this.redis.execute(any(RedisCallback.class))).thenAnswer(invocation -> {
			RedisCallback<?> callback = invocation.getArgument(0);
			return callback.doInRedis(this.standaloneConnection);
		});
		when(this.standaloneConnection.getNativeConnection()).thenReturn(this.nativeAsync);
		when(this.clusterConnection.getNativeConnection()).thenReturn(this.nativeAsync);
		when(this.nativeAsync.sscan(any(byte[].class), any(ScanCursor.class), any(ScanArgs.class)))
			.thenAnswer(invocation -> answerNativeSetScan(invocation));
	}

	private RedisFuture<ValueScanCursor<byte[]>> answerNativeSetScan(InvocationOnMock invocation) {
		String key = new String(invocation.getArgument(0), StandardCharsets.UTF_8);
		String cursor = ((ScanCursor) invocation.getArgument(1)).getCursor();
		this.nativeSetScanCalls.incrementAndGet();
		this.nativeSetScanKeys.add(key);
		this.nativeSetScanCursors.add(cursor);
		if (this.failNativeSetScan != null) {
			throw this.failNativeSetScan;
		}
		if (this.hangNativeSetScan) {
			CompletableFuture<ValueScanCursor<byte[]>> never = new CompletableFuture<>();
			RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
			when(future.toCompletableFuture()).thenReturn(never);
			this.lastNativeSetScanCompletable = never;
			this.lastNativeSetScanFuture = future;
			return future;
		}
		if (this.nativeSetScanAsyncFailure) {
			CompletableFuture<ValueScanCursor<byte[]>> failed = new CompletableFuture<>();
			failed.completeExceptionally(new IllegalStateException("模拟原生 SSCAN 异步失败"));
			RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
			when(future.toCompletableFuture()).thenReturn(failed);
			this.lastNativeSetScanFuture = future;
			return future;
		}
		if (this.nativeSetScanReturnsNullPage) {
			RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
			when(future.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(null));
			this.lastNativeSetScanFuture = future;
			return future;
		}
		List<List<String>> pages = this.setScanPages.get(key);
		List<String> members;
		String nextCursor;
		if (pages != null) {
			int index = "0".equals(cursor) ? 0 : Integer.parseInt(cursor);
			members = index < pages.size() ? pages.get(index) : List.of();
			nextCursor = index + 1 < pages.size() ? String.valueOf(index + 1) : "0";
		}
		else {
			Set<String> membersByKey = this.sets.get(key);
			members = membersByKey == null ? List.of() : new ArrayList<>(membersByKey);
			nextCursor = "0";
		}
		if (this.nativeSetScanCursorOverride != null) {
			nextCursor = this.nativeSetScanCursorOverride;
		}
		ValueScanCursor<byte[]> page = mock(ValueScanCursor.class);
		List<byte[]> values = members.stream().map(member -> member.getBytes(StandardCharsets.UTF_8)).toList();
		when(page.getValues()).thenReturn(values);
		when(page.getCursor()).thenReturn(nextCursor);
		RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
		when(future.toCompletableFuture()).thenReturn(CompletableFuture.completedFuture(page));
		this.lastNativeSetScanFuture = future;
		return future;
	}

	/**
	 * pipeline 内的 {@code eval}：只建模销毁/记忆面实际使用的脚本（TYPE+DEL、staging 丢弃）。
	 */
	private long evalScript(byte[] script, byte[][] keysAndArgs) {
		String body = new String(script, StandardCharsets.UTF_8);
		if (body.contains("PURGE_TYPE_DEL")) {
			String key = text(keysAndArgs[0]);
			String expected = text(keysAndArgs[1]).toLowerCase();
			String actual = typeOf(key);
			if (actual == null) {
				return 0L;
			}
			if (!actual.equals(expected)) {
				return -1L;
			}
			return Boolean.TRUE.equals(remove(key)) ? 1L : 0L;
		}
		if (body.contains("STAGING_DISCARD")) {
			String key = text(keysAndArgs[0]);
			String indexKey = text(keysAndArgs[1]);
			String token = text(keysAndArgs[2]);
			long deleted = Boolean.TRUE.equals(remove(key)) ? 1L : 0L;
			Set<String> index = this.sets.get(indexKey);
			if (index != null) {
				index.remove(token);
			}
			return deleted;
		}
		throw new IllegalStateException("pipeline 未建模的脚本：" + body);
	}

	private String typeOf(String key) {
		if (this.strings.containsKey(key)) {
			return "string";
		}
		if (this.hashes.containsKey(key)) {
			return "hash";
		}
		if (this.lists.containsKey(key)) {
			return "list";
		}
		if (this.sets.containsKey(key)) {
			return "set";
		}
		if (this.zsets.containsKey(key)) {
			return "zset";
		}
		return null;
	}

	private static String text(Object value) {
		if (value instanceof byte[] bytes) {
			return new String(bytes, StandardCharsets.UTF_8);
		}
		return String.valueOf(value);
	}

	private List<Object> executionAcquire(String key, String owner, String purgeId, long nowMs, long leaseTtlMs) {
		Map<String, Object> rec = readRecord(key);
		if (rec == null) {
			return List.of(0L, "MISSING", "");
		}
		if (!purgeId.equals(String.valueOf(rec.get("purgeId")))) {
			return List.of(0L, "PURGE_MISMATCH", this.strings.get(key));
		}
		long expires = longValue(rec.get("leaseExpiresAtMs"));
		if (expires > nowMs) {
			return List.of(0L, "BUSY", this.strings.get(key));
		}
		long epoch = longValue(rec.get("executionEpoch")) + 1L;
		rec.put("executionOwner", owner);
		rec.put("executionEpoch", epoch);
		rec.put("leaseExpiresAtMs", String.valueOf(nowMs + leaseTtlMs));
		rec.put("phase", "ACQUIRED");
		String encoded = writeRecord(key, rec);
		return List.of(1L, Long.toString(epoch), encoded);
	}

	private Long executionWrite(String key, String owner, long epoch, String requireLive, String encoded,
			long nowMs) {
		Map<String, Object> rec = readRecord(key);
		if (rec == null || !matchesOwner(rec, owner, epoch)) {
			return 0L;
		}
		if ("1".equals(requireLive) && leaseExpiry(rec) <= nowMs) {
			return 0L;
		}
		this.strings.put(key, encoded);
		return 1L;
	}

	private Long executionRenew(String key, String owner, long epoch, long nowMs, long leaseTtlMs) {
		Map<String, Object> rec = readRecord(key);
		if (rec == null || !matchesOwner(rec, owner, epoch) || leaseExpiry(rec) <= nowMs) {
			return 0L;
		}
		rec.put("leaseExpiresAtMs", String.valueOf(nowMs + leaseTtlMs));
		writeRecord(key, rec);
		return 1L;
	}

	private Long executionDelete(String key, String owner, long epoch, long nowMs) {
		Map<String, Object> rec = readRecord(key);
		if (rec == null || !matchesOwner(rec, owner, epoch) || leaseExpiry(rec) <= nowMs) {
			return 0L;
		}
		return Boolean.TRUE.equals(remove(key)) ? 1L : 0L;
	}

	private static boolean matchesOwner(Map<String, Object> rec, String owner, long epoch) {
		if (!owner.equals(String.valueOf(rec.get("executionOwner")))) {
			return false;
		}
		return longValue(rec.get("executionEpoch")) == epoch;
	}

	private static long leaseExpiry(Map<String, Object> rec) {
		return longValue(rec.get("leaseExpiresAtMs"));
	}

	private static long longValue(Object value) {
		if (value instanceof Number number) {
			return number.longValue();
		}
		if (value instanceof String text) {
			try {
				return Long.parseLong(text);
			}
			catch (NumberFormatException ignored) {
				return 0L;
			}
		}
		return 0L;
	}

	private Map<String, Object> readRecord(String key) {
		String raw = this.strings.get(key);
		if (raw == null) {
			return null;
		}
		try {
			return this.json.readValue(raw, Map.class);
		}
		catch (Exception ex) {
			return null;
		}
	}

	/**
	 * 按 Redis cjson 的语义编码台账：Lua 数值写成 JSON number、字符串写成 JSON string。
	 *
	 * <p>不能直接 {@code valueToTree(rec)}：{@code AiJsonUtils} 把 Long 序列化为十进制字符串，
	 * 用它编码会把 Lua number 写成 string，掩盖"哪些字段必须保持数值"的契约。
	 */
	private String writeRecord(String key, Map<String, Object> rec) {
		try {
			com.fasterxml.jackson.databind.node.ObjectNode node = this.json.createObjectNode();
			for (Map.Entry<String, Object> entry : rec.entrySet()) {
				Object value = entry.getValue();
				if (value == null) {
					node.putNull(entry.getKey());
				}
				else if (value instanceof Number number) {
					node.put(entry.getKey(), number.longValue());
				}
				else {
					node.put(entry.getKey(), String.valueOf(value));
				}
			}
			String encoded = this.json.writeValueAsString(node);
			this.strings.put(key, encoded);
			return encoded;
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private Boolean remove(String key) {
		if (this.failDeleteContaining != null && key.contains(this.failDeleteContaining)) {
			throw new IllegalStateException("模拟 DEL 失败：" + key);
		}
		this.deleted.add(key);
		boolean existed = this.strings.remove(key) != null;
		existed |= this.hashes.remove(key) != null;
		existed |= this.lists.remove(key) != null;
		existed |= this.sets.remove(key) != null;
		existed |= this.zsets.remove(key) != null;
		this.ttls.remove(key);
		return existed;
	}

	private static Object[] tail(Object[] args, int from) {
		List<Object> values = new ArrayList<>();
		for (int i = from; i < args.length; i++) {
			if (args[i] instanceof Object[] nested) {
				values.addAll(List.of(nested));
			}
			else {
				values.add(args[i]);
			}
		}
		return values.toArray();
	}

	private Cursor<byte[]> cursorMatching(String glob, Collection<String> source, Runnable onClose) {
		List<byte[]> keys = new ArrayList<>();
		for (String key : source) {
			if (glob == null || globMatches(glob, key)) {
				keys.add(key.getBytes(StandardCharsets.UTF_8));
			}
		}
		return new BytesCursor(keys, onClose, this.beforeHasNext, this.hasNextCalls);
	}

	/** 增加一个 cluster master（默认无键；测试显式分配）。 */
	RedisClusterNode addClusterMaster(String host, int port) {
		RedisClusterNode node = mock(RedisClusterNode.class);
		when(node.isMaster()).thenReturn(true);
		when(node.getHost()).thenReturn(host);
		when(node.getPort()).thenReturn(port);
		this.clusterMasters.add(node);
		this.clusterNodeKeys.put(node, ConcurrentHashMap.newKeySet());
		return node;
	}

	/** 把一个键分配给指定 master（模拟 Cluster 分片）。 */
	void assignToMaster(RedisClusterNode node, String... keys) {
		this.clusterNodeKeys.computeIfAbsent(node, ignored -> ConcurrentHashMap.newKeySet())
			.addAll(List.of(keys));
	}

	private Set<String> allKeys() {
		Set<String> keys = new LinkedHashSet<>();
		keys.addAll(this.strings.keySet());
		keys.addAll(this.hashes.keySet());
		keys.addAll(this.lists.keySet());
		keys.addAll(this.sets.keySet());
		keys.addAll(this.zsets.keySet());
		return keys;
	}

	/**
	 * Redis {@code stringmatchlen} 的忠实复刻（本替身只建模产品代码真正用到的 glob 子集）。
	 *
	 * <h2>为什么不能再用正则翻译</h2>
	 * 旧实现把 {@code [} / {@code ]} 当<b>字面字符</b>转义，比真 Redis 宽松得多：
	 * 真 Redis 里 {@code [} 开启字符类（{@code [^…]} 取反、{@code a-c} 区间、无 {@code ]} 时吃到模式末尾），
	 * {@code \} 转义下一字符。用它验证"sessionId 含 {@code [} 时销毁是否漏删自己的 staging 键"
	 * 会得到<b>假绿</b>——正是 review I1 指出的"替身掩盖缺陷"。因此这里直接按字符逐位匹配。
	 */
	static boolean globMatches(String pattern, String key) {
		int p = 0;
		int k = 0;
		int starP = -1;
		int starK = -1;
		while (k < key.length()) {
			char pc = p < pattern.length() ? pattern.charAt(p) : 0;
			if (pc == '*') {
				starP = ++p;
				starK = k;
				continue;
			}
			boolean matched = false;
			int next = 0;
			if (p < pattern.length()) {
				next = singleMatches(pattern, p, key.charAt(k));
				matched = next > 0;
			}
			if (matched) {
				p = next;
				k++;
				continue;
			}
			if (starP >= 0) {
				// 回溯到上一个 '*'：让它多吃一个字符
				p = starP;
				k = ++starK;
				continue;
			}
			return false;
		}
		while (p < pattern.length() && pattern.charAt(p) == '*') {
			p++;
		}
		return p == pattern.length();
	}

	/**
	 * 单个模式单元对单个字符的匹配。
	 *
	 * @return 匹配时返回<b>下一个模式位置</b>（&gt;0）；不匹配返回 0
	 */
	private static int singleMatches(String pattern, int p, char c) {
		char pc = pattern.charAt(p);
		switch (pc) {
			case '\\':
				if (p + 1 >= pattern.length()) {
					return c == '\\' ? p + 1 : 0;
				}
				return pattern.charAt(p + 1) == c ? p + 2 : 0;
			case '[': {
				int i = p + 1;
				boolean negate = i < pattern.length() && pattern.charAt(i) == '^';
				if (negate) {
					i++;
				}
				boolean matched = false;
				boolean closed = false;
				while (i < pattern.length()) {
					char current = pattern.charAt(i);
					if (current == '\\' && i + 1 < pattern.length()) {
						if (pattern.charAt(i + 1) == c) {
							matched = true;
						}
						i += 2;
						continue;
					}
					if (current == ']') {
						closed = true;
						i++;
						break;
					}
					if (i + 2 < pattern.length() && pattern.charAt(i + 1) == '-' && pattern.charAt(i + 2) != ']') {
						char from = current;
						char to = pattern.charAt(i + 2);
						if (from > to) {
							char swap = from;
							from = to;
							to = swap;
						}
						if (c >= from && c <= to) {
							matched = true;
						}
						i += 3;
						continue;
					}
					if (current == c) {
						matched = true;
					}
					i++;
				}
				if (negate) {
					matched = !matched;
				}
				if (!matched) {
					return 0;
				}
				// 未闭合的字符类吃到模式末尾：真 Redis 里它仍然只匹配一个字符，之后就要求键结束。
				return closed ? i : pattern.length();
			}
			case '?':
				return p + 1;
			default:
				return pc == c ? p + 1 : 0;
		}
	}

	/**
	 * 进程内 {@link Cursor} 替身：一次返回快照列表（SSCAN/ZSCAN 的语义面）。
	 */
	private static final class ListCursor<T> implements Cursor<T> {

		private final Iterator<T> iterator;

		private boolean closed;

		ListCursor(List<T> values) {
			this.iterator = values.iterator();
		}

		@Override
		public boolean hasNext() {
			return !this.closed && this.iterator.hasNext();
		}

		@Override
		public T next() {
			return this.iterator.next();
		}

		@Override
		public void close() {
			this.closed = true;
		}

		@Override
		public boolean isClosed() {
			return this.closed;
		}

		@Override
		public long getCursorId() {
			return 0;
		}

		@Override
		public Cursor.CursorId getId() {
			return Cursor.CursorId.of(0);
		}

		@Override
		public long getPosition() {
			return 0;
		}

	}

	private static final class BytesCursor implements Cursor<byte[]> {

		private final Iterator<byte[]> iterator;

		private final Runnable onClose;

		private final Runnable beforeHasNext;

		private final AtomicInteger hasNextCalls;

		private boolean closed;

		BytesCursor(List<byte[]> keys, Runnable onClose, Runnable beforeHasNext, AtomicInteger hasNextCalls) {
			this.iterator = keys.iterator();
			this.onClose = onClose;
			this.beforeHasNext = beforeHasNext;
			this.hasNextCalls = hasNextCalls;
		}

		@Override
		public boolean hasNext() {
			this.hasNextCalls.incrementAndGet();
			if (this.beforeHasNext != null) {
				this.beforeHasNext.run();
			}
			return !this.closed && this.iterator.hasNext();
		}

		@Override
		public byte[] next() {
			return this.iterator.next();
		}

		@Override
		public void close() {
			if (!this.closed) {
				this.closed = true;
				this.onClose.run();
			}
		}

		@Override
		public boolean isClosed() {
			return this.closed;
		}

		@Override
		public long getCursorId() {
			return 0;
		}

		@Override
		public Cursor.CursorId getId() {
			return Cursor.CursorId.of(0);
		}

		@Override
		public long getPosition() {
			return 0;
		}

	}
}
