package com.example.configmgr.ai.memory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话记忆仓储（{@code chat:mem:*}）的进程内 Redis 替身。
 *
 * <p>与 {@code FakeLeaseRedis} / {@code FakeFrameRedis} 同口径：<b>不为测试起真实 Redis</b>，
 * 建模面 = 产品代码实际发出的命令。本类补上 Cluster 记忆面修复所必需的：
 *
 * <ul>
 * <li><b>{@code RENAME}</b>：源键必须存在；成功时整表覆盖目标键并继承源键 TTL；
 * 记录<b>每一次</b>源/目标键（并发用例据此断言两次保存用了不同 staging）；</li>
 * <li><b>hash slot</b>：逐字复刻 Redis 的 CRC16-XMODEM mod 16384 + hash tag 优先规则；
 * {@link #enableClusterMode()} 打开后，多键脚本与多键命令（本类只有 RENAME）跨槽即抛
 * {@link CrossSlotException}，单键脚本/命令照常；</li>
 * <li><b>{@code STAGE_WRITE} 两键脚本</b>：{@code RPUSH staging + SADD 索引 token + PEXPIRE 两键}
 * 的原子语义替身 —— staging 与索引 token 同时落库并带同一 TTL；失败注入按真实脚本写序
 * （SADD/PEXPIRE 报错不回滚已写内容，调用方 finally 的 {@code STAGING_DISCARD} 负责清理）；</li>
 * <li><b>失败注入</b>：{@link #failPush}（staging RPUSH）、{@link #failIndexAdd}（staging 索引 SADD）、
 * {@link #failExpire}（两键 PEXPIRE）、{@link #failRename}、{@link #failDelete} 分别在对应阶段抛错；</li>
 * <li><b>并发注入点</b>：{@link #afterStageWrite} 在 staging 写完后、RENAME 前执行，
 * 用来把两次保存的交错窗口固定下来。</li>
 * </ul>
 *
 * <p><b>兼容旧路径</b>：{@code rightPushAll + expire} 仍被建模（RED 阶段产品代码尚未切到
 * {@code STAGE_WRITE} 时，用例也能跑到断言处而不是卡在替身不识别命令上）。
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
final class FakeMemoryRedis {

	static final String STAGE_WRITE_MARK = "STAGE_WRITE";

	/** staging 丢弃脚本标记（DEL staging + SREM token + 索引 TTL/空集合清理）。 */
	static final String STAGING_DISCARD_MARK = "STAGING_DISCARD";

	/** staging→final 提交脚本标记（与仓储脚本正文一致）。 */
	static final String STAGING_COMMIT_MARK = "STAGING_COMMIT";

	/** 按轮合并 CAS 脚本标记（与仓储脚本正文一致）。 */
	static final String MERGE_CAS_MARK = "MERGE_CAS";

	/** 清空脚本标记（与仓储脚本正文一致）。 */
	static final String CLEAR_MARK = "MEMORY_CLEAR";

	/** LIST 键面（tagged final / legacy / staging）。 */
	final Map<String, List<String>> lists = new ConcurrentHashMap<>();

	/** STRING 键面（会话级合并 CAS 的版本键）。 */
	final Map<String, String> values = new ConcurrentHashMap<>();

	/** SET 键面（全局会话 id 索引 {@code chat:mem:__ids__}）。 */
	final Map<String, Set<String>> sets = new ConcurrentHashMap<>();

	/** 键 → 最近一次设置的 TTL（RENAME 时随源键搬到目标键）。 */
	final Map<String, Duration> expiries = new ConcurrentHashMap<>();

	/** 每一次成功 RENAME 的源键（并发保存应得到两个不同 staging）。 */
	final List<String> renameSources = new CopyOnWriteArrayList<>();

	/** 每一次模板级 DEL 的键（删除路径应同时清 tagged + legacy）。 */
	final List<String> deletedKeys = new CopyOnWriteArrayList<>();

	/** 最近一次 staging 键（失败路径断言孤儿/TTL 用）。 */
	volatile String lastStageKey;

	/** 置 true = 按原生 Cluster 口径判槽（多键命令跨槽即抛 {@link CrossSlotException}）。 */
	volatile boolean clusterMode;

	/** 置 true = 模拟 staging 写入失败（脚本内 RPUSH）。 */
	volatile boolean failPush;

	/** 置 true = 模拟 staging TTL 失败（脚本内 PEXPIRE）。 */
	volatile boolean failExpire;

	/** 置 true = 模拟 {@code RENAME} 失败。 */
	volatile boolean failRename;

	/**
	 * 置 true = 模拟 {@code RENAME} <b>服务端已生效、回包丢失</b>（Lettuce 超时/断连的典型形态）：
	 * 覆盖照常发生，然后向调用方抛错。与 {@link #failRename}（没生效就失败）必须区分 ——
	 * 前者是"写者以为失败、数据其实已经在 Redis 里"的窗口。
	 */
	volatile boolean loseRenameReply;

	/** 置 true = 模拟索引 {@code SADD} 失败（RENAME 已成功之后）。 */
	volatile boolean failIndexAdd;

	/** 置 true = 模拟清理/删除 {@code DEL} 失败。 */
	volatile boolean failDelete;

	/** staging 写完、RENAME 之前的并发注入点。 */
	volatile Runnable afterStageWrite;

	/**
	 * 合并 CAS 脚本执行<b>之前</b>的并发注入点（模拟"另一实例在两拍之间落下自己的写"）。
	 */
	volatile Runnable beforeScript;

	final AtomicInteger scriptCalls = new AtomicInteger();

	final AtomicInteger casAttempts = new AtomicInteger();

	final AtomicInteger stageWrites = new AtomicInteger();

	final AtomicInteger pushes = new AtomicInteger();

	final AtomicInteger expires = new AtomicInteger();

	final AtomicInteger renames = new AtomicInteger();

	final AtomicInteger deletes = new AtomicInteger();

	final AtomicInteger indexAdds = new AtomicInteger();

	final AtomicInteger indexRemoves = new AtomicInteger();

	volatile String lastRenameSource;

	volatile String lastRenameTarget;

	volatile String lastScriptBody;

	volatile List<String> lastScriptKeys = List.of();

	/** 最近一次模板级 {@code DEL} 的键清单。 */
	volatile List<String> lastDeletedKeys = List.of();

	final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ListOperations<String, String> listOps = mock(ListOperations.class);

	private final SetOperations<String, String> setOps = mock(SetOperations.class);

	private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

	FakeMemoryRedis() {
		when(this.redis.opsForList()).thenReturn(this.listOps);
		when(this.redis.opsForSet()).thenReturn(this.setOps);
		when(this.redis.opsForValue()).thenReturn(this.valueOps);

		when(this.valueOps.get(anyString())).thenAnswer(invocation -> this.values.get(invocation.getArgument(0)));
		when(this.valueOps.increment(anyString(), anyLong())).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			long delta = invocation.getArgument(1);
			long next = Long.parseLong(this.values.getOrDefault(key, "0")) + delta;
			this.values.put(key, Long.toString(next));
			return next;
		});

		when(this.listOps.rightPushAll(anyString(), anyCollection())).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			this.lastStageKey = key;
			if (this.failPush) {
				throw new IllegalStateException("RPUSH 失败（模拟 Redis 抖动）");
			}
			Collection<String> values = invocation.getArgument(1);
			List<String> list = mutableList(key);
			synchronized (list) {
				list.addAll(values);
			}
			this.pushes.incrementAndGet();
			afterStageWritten();
			return (long) list.size();
		});
		when(this.listOps.range(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
			List<String> list = this.lists.get((String) invocation.getArgument(0));
			if (list == null || list.isEmpty()) {
				return List.of();
			}
			long start = (Long) invocation.getArgument(1);
			long stop = (Long) invocation.getArgument(2);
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

		when(this.redis.delete(anyString())).thenAnswer(invocation -> {
			if (this.failDelete) {
				throw new IllegalStateException("DEL 失败（模拟 Redis 抖动）");
			}
			String key = invocation.getArgument(0);
			this.deletes.incrementAndGet();
			this.deletedKeys.add(key);
			this.lastDeletedKeys = List.of(key);
			return remove(key);
		});
		when(this.redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation -> {
			if (this.failExpire) {
				throw new IllegalStateException("EXPIRE 失败（模拟 Redis 抖动）");
			}
			this.expiries.put(invocation.getArgument(0), invocation.getArgument(1));
			this.expires.incrementAndGet();
			return true;
		});
		when(this.redis.hasKey(anyString())).thenAnswer(invocation -> hasKey(invocation.getArgument(0)));
		doAnswer(invocation -> {
			String source = invocation.getArgument(0);
			String target = invocation.getArgument(1);
			assertSameSlot(List.of(source, target));
			if (this.failRename) {
				throw new IllegalStateException("RENAME 失败（模拟 Redis 抖动）");
			}
			List<String> sourceList = this.lists.get(source);
			if (sourceList == null) {
				// 真 Redis：ERR no such key（Spring 转成 RedisSystemException）
				throw new RedisSystemException("ERR no such key（RENAME source 不存在：" + source + "）", null);
			}
			List<String> copy;
			synchronized (sourceList) {
				copy = new ArrayList<>(sourceList);
			}
			this.lists.put(target, new CopyOnWriteArrayList<>(copy));
			this.lists.remove(source);
			Duration ttl = this.expiries.remove(source);
			if (ttl != null) {
				this.expiries.put(target, ttl);
			}
			this.renames.incrementAndGet();
			this.renameSources.add(source);
			this.lastRenameSource = source;
			this.lastRenameTarget = target;
			if (this.loseRenameReply) {
				// 服务端已生效、回包丢失：数据在 Redis 里（final 键已就位），调用方只看到异常。
				throw new IllegalStateException("RENAME 回包丢失（模拟 Lettuce 超时：服务端已生效）");
			}
			return null;
		}).when(this.redis).rename(anyString(), anyString());

		when(this.setOps.members(anyString())).thenAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			return members == null ? Set.of() : new LinkedHashSet<>(members);
		});
		when(this.setOps.isMember(anyString(), (Object) any())).thenAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			return members != null && members.contains(String.valueOf((Object) invocation.getArgument(1)));
		});
		doAnswer(invocation -> {
			if (this.failIndexAdd) {
				throw new IllegalStateException("SADD 失败（模拟 Redis 抖动）");
			}
			Set<String> members = mutableSet(invocation.getArgument(0));
			Object[] values = tail(invocation.getArguments(), 1);
			for (Object value : values) {
				members.add(String.valueOf(value));
			}
			this.indexAdds.incrementAndGet();
			return (long) values.length;
		}).when(this.setOps).add(anyString(), any());
		doAnswer(invocation -> {
			Set<String> members = this.sets.get(invocation.getArgument(0));
			Object[] values = tail(invocation.getArguments(), 1);
			long removed = 0L;
			if (members != null) {
				for (Object value : values) {
					if (members.remove(String.valueOf(value))) {
						removed++;
					}
				}
			}
			this.indexRemoves.incrementAndGet();
			return removed;
		}).when(this.setOps).remove(anyString(), any());

		when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
			this.scriptCalls.incrementAndGet();
			List<?> keys = invocation.getArgument(1);
			assertSameSlot(keys);
			String body = ((RedisScript<?>) invocation.getArgument(0)).getScriptAsString();
			this.lastScriptBody = body;
			this.lastScriptKeys = List.of(String.valueOf(keys.get(0)));
			if (body.contains(STAGING_COMMIT_MARK)) {
				return stagingCommit(keys.stream().map(String::valueOf).toList(), tail(invocation.getArguments(), 2));
			}
			if (body.contains(STAGING_DISCARD_MARK)) {
				return stagingDiscard(keys.stream().map(String::valueOf).toList(),
						tail(invocation.getArguments(), 2));
			}
			if (body.contains(STAGE_WRITE_MARK)) {
				return stageWrite(keys.stream().map(String::valueOf).toList(),
						tail(invocation.getArguments(), 2));
			}
			if (body.contains(MERGE_CAS_MARK)) {
				return mergeCas(keys.stream().map(String::valueOf).toList(), tail(invocation.getArguments(), 2));
			}
			if (body.contains(CLEAR_MARK)) {
				return memoryClear(keys.stream().map(String::valueOf).toList(), tail(invocation.getArguments(), 2));
			}
			throw new UnsupportedOperationException("未建模的脚本：" + body);
		});
	}

	// ── 脚本语义：STAGE_WRITE（单键 RPUSH + PEXPIRE） ─────────────────────

	/**
	 * {@code STAGE_WRITE}（两键）：{@code RPUSH staging + SADD 索引 token + PEXPIRE 两键}。
	 *
	 * <p>失败注入按真实脚本写序：{@code failPush} 在任何写之前；{@code failIndexAdd} 在 RPUSH
	 * 之后、SADD 之前（真实 Lua 错误不回滚已写的 LIST）；{@code failExpire} 在两笔写之后、
	 * PEXPIRE 之前。调用方 finally 的 {@code STAGING_DISCARD} 负责清理残留。
	 */
	private Long stageWrite(List<String> keys, Object[] args) {
		String key = keys.get(0);
		String indexKey = keys.get(1);
		this.lastStageKey = key;
		this.stageWrites.incrementAndGet();
		if (this.failPush) {
			throw new IllegalStateException("RPUSH 失败（模拟 Redis 抖动）");
		}
		// 脚本 ARGV：1=ttl，2=staging token，3..=消息 JSON（token 不能进 LIST，否则会被当消息反序列化）。
		List<String> values = new ArrayList<>();
		for (int i = 2; i < args.length; i++) {
			values.add(String.valueOf(args[i]));
		}
		List<String> list = mutableList(key);
		synchronized (list) {
			list.addAll(values);
		}
		this.pushes.incrementAndGet();
		if (this.failIndexAdd) {
			// 真实脚本顺序：RPUSH 已生效，SADD 报错后整条 EVAL 失败（不回滚 LIST）。
			throw new IllegalStateException("SADD 失败（模拟 staging 索引写抖动）");
		}
		Set<String> index = mutableSet(indexKey);
		index.add(String.valueOf(args[1]));
		this.indexAdds.incrementAndGet();
		long ttlMillis = args.length == 0 ? 0L : Long.parseLong(String.valueOf(args[0]));
		if (ttlMillis > 0L) {
			if (this.failExpire) {
				// 真实脚本顺序：LIST/SADD 已生效，PEXPIRE 报错后整条 EVAL 失败（不回滚已写内容）。
				throw new IllegalStateException("PEXPIRE 失败（模拟 Redis 抖动）");
			}
			this.expiries.put(key, Duration.ofMillis(ttlMillis));
			this.expiries.put(indexKey, Duration.ofMillis(ttlMillis));
			this.expires.incrementAndGet();
			this.expires.incrementAndGet();
		}
		afterStageWritten();
		return (long) values.size();
	}

	/** {@code STAGING_DISCARD}：DEL staging + SREM token + 索引 TTL/空集合清理。 */
	private Long stagingDiscard(List<String> keys, Object[] args) {
		String staging = keys.get(0);
		String indexKey = keys.get(1);
		String token = String.valueOf(args[0]);
		long ttlMillis = Long.parseLong(String.valueOf(args[1]));
		if (this.failDelete) {
			throw new IllegalStateException("DEL 失败（模拟 Redis 抖动）");
		}
		boolean deleted = this.lists.remove(staging) != null;
		if (deleted) {
			this.deletes.incrementAndGet();
			this.deletedKeys.add(staging);
			this.lastDeletedKeys = List.of(staging);
		}
		this.expiries.remove(staging);
		Set<String> index = this.sets.get(indexKey);
		if (index != null) {
			index.remove(token);
		}
		this.indexRemoves.incrementAndGet();
		if (index != null) {
			if (ttlMillis > 0L) {
				this.expiries.put(indexKey, Duration.ofMillis(ttlMillis));
			}
			if (index.isEmpty()) {
				this.sets.remove(indexKey);
				this.expiries.remove(indexKey);
			}
		}
		return deleted ? 1L : 0L;
	}


	/**
	 * {@code STAGING_COMMIT} 的逐行复刻：RENAME staging→final（源缺失即失败）、SREM token、
	 * 索引键 TTL 续期与空集合清理，返回 1。
	 */
	private Long stagingCommit(List<String> keys, Object[] args) {
		String staging = keys.get(0);
		String finalKey = keys.get(1);
		String indexKey = keys.get(2);
		String token = String.valueOf(args[0]);
		long ttlMillis = Long.parseLong(String.valueOf(args[1]));
		List<String> source = this.lists.get(staging);
		if (source == null) {
			throw new RedisSystemException("ERR no such key（STAGING_COMMIT source 不存在：" + staging + "）", null);
		}
		if (this.failRename) {
			throw new IllegalStateException("RENAME 失败（模拟 Redis 抖动）");
		}
		List<String> copy;
		synchronized (source) {
			copy = new ArrayList<>(source);
		}
		this.lists.put(finalKey, new CopyOnWriteArrayList<>(copy));
		this.lists.remove(staging);
		Duration ttl = this.expiries.remove(staging);
		if (ttl != null) {
			this.expiries.put(finalKey, ttl);
		}
		this.renames.incrementAndGet();
		this.renameSources.add(staging);
		this.lastRenameSource = staging;
		this.lastRenameTarget = finalKey;
		if (this.loseRenameReply) {
			// 服务端已生效、回包丢失：final 已就位，但调用方只看到异常（与 rename() 路径同形）。
			throw new IllegalStateException("RENAME 回包丢失（模拟 Lettuce 超时：服务端已生效）");
		}
		Set<String> index = this.sets.get(indexKey);
		this.indexRemoves.incrementAndGet();
		if (index != null) {
			index.remove(token);
			if (ttlMillis > 0L) {
				this.expiries.put(indexKey, Duration.ofMillis(ttlMillis));
			}
			if (index.isEmpty()) {
				this.sets.remove(indexKey);
				this.expiries.remove(indexKey);
			}
		}
		return 1L;
	}

	// ── 脚本语义：MERGE_CAS（会话级 CAS + RENAME/DEL） ─────────────────────

	/**
	 * {@code MERGE_CAS} 的替身：先跑并发注入点（模拟另一实例在两拍之间落下自己的写），再按
	 * 版本键做 CAS —— 不匹配返回 {@code -1}（调用方重读再合并），匹配则 RENAME staging→final
	 * （或 DEL）并推进版本。ARGV[1]=expected、ARGV[2]=mode、ARGV[3]=ttl 毫秒。
	 */
	private Long mergeCas(List<String> keys, Object[] args) {
		this.casAttempts.incrementAndGet();
		Runnable hook = this.beforeScript;
		if (hook != null) {
			hook.run();
		}
		String expected = String.valueOf(args[0]);
		String expectedGen = String.valueOf(args[1]);
		String mode = String.valueOf(args[2]);
		long ttlMillis = Long.parseLong(String.valueOf(args[3]));
		String versionKey = keys.get(2);
		String generationKey = keys.get(3);
		String gen = this.values.getOrDefault(generationKey, "0");
		if (!gen.equals(expectedGen)) {
			return -2L;
		}
		String current = this.values.getOrDefault(versionKey, "0");
		if (!current.equals(expected)) {
			return -1L;
		}
		if ("delete".equals(mode)) {
			remove(keys.get(1));
		}
		else {
			String staging = keys.get(0);
			List<String> source = this.lists.get(staging);
			if (source == null) {
				throw new RedisSystemException("ERR no such key（MERGE_CAS source 不存在：" + staging + "）", null);
			}
			List<String> copy;
			synchronized (source) {
				copy = new ArrayList<>(source);
			}
			this.lists.put(keys.get(1), new CopyOnWriteArrayList<>(copy));
			this.lists.remove(staging);
			Duration ttl = this.expiries.remove(staging);
			if (ttl != null) {
				this.expiries.put(keys.get(1), ttl);
			}
			this.renames.incrementAndGet();
			this.renameSources.add(staging);
			this.lastRenameSource = staging;
			this.lastRenameTarget = keys.get(1);
		}
		if (keys.size() > 4) {
			String indexKey = keys.get(4);
			String token = String.valueOf(args[4]);
			Set<String> index = this.sets.get(indexKey);
			this.indexRemoves.incrementAndGet();
			if (index != null) {
				index.remove(token);
				if (ttlMillis > 0L) {
					this.expiries.put(indexKey, Duration.ofMillis(ttlMillis));
				}
				if (index.isEmpty()) {
					this.sets.remove(indexKey);
					this.expiries.remove(indexKey);
				}
			}
		}
		if (ttlMillis > 0L) {
			this.expiries.put(versionKey, Duration.ofMillis(ttlMillis));
			this.expiries.put(generationKey, Duration.ofMillis(ttlMillis));
		}
		long next = Long.parseLong(this.values.getOrDefault(versionKey, "0")) + 1L;
		this.values.put(versionKey, Long.toString(next));
		return 1L;
	}

	/**
	 * {@code MEMORY_CLEAR} 的替身：一条脚本里 DEL 数据键 + 推进代次 + 推进版本 + 续 TTL
	 * （ARGV[1] = TTL 毫秒；KEYS = [data, version, generation]，调用方已保证同槽）。
	 */
	private Long memoryClear(List<String> keys, Object[] args) {
		long ttlMillis = Long.parseLong(String.valueOf(args[0]));
		String dataKey = keys.get(0);
		String versionKey = keys.get(1);
		String generationKey = keys.get(2);
		this.deletes.incrementAndGet();
		this.deletedKeys.add(dataKey);
		this.lastDeletedKeys = List.of(dataKey);
		remove(dataKey);
		this.values.put(generationKey, Long.toString(Long.parseLong(this.values.getOrDefault(generationKey, "0")) + 1L));
		this.values.put(versionKey, Long.toString(Long.parseLong(this.values.getOrDefault(versionKey, "0")) + 1L));
		if (ttlMillis > 0L) {
			this.expiries.put(versionKey, Duration.ofMillis(ttlMillis));
			this.expiries.put(generationKey, Duration.ofMillis(ttlMillis));
		}
		return 1L;
	}

	private void afterStageWritten() {
		Runnable hook = this.afterStageWrite;
		if (hook != null) {
			hook.run();
		}
	}

	// ── Cluster 槽口径（与 FakeLeaseRedis 同一算法，独立一份避免测试包互相依赖） ──

	static final int SLOT_COUNT = 16384;

	public static int slot(String key) {
		return crc16(hashTagOf(key)) & (SLOT_COUNT - 1);
	}

	static int crc16(String value) {
		int crc = 0;
		for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
			crc ^= (raw & 0xFF) << 8;
			for (int bit = 0; bit < 8; bit++) {
				crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1);
				crc &= 0xFFFF;
			}
		}
		return crc;
	}

	static String hashTagOf(String key) {
		int open = key.indexOf('{');
		if (open < 0) {
			return key;
		}
		int close = key.indexOf('}', open + 1);
		if (close <= open + 1) {
			return key;
		}
		return key.substring(open + 1, close);
	}

	void enableClusterMode() {
		this.clusterMode = true;
	}

	/** 多键命令的槽校验：真 Redis Cluster 下 KEYS 不同槽回 {@code CROSSSLOT}。 */
	void assertSameSlot(List<?> keys) {
		if (!this.clusterMode || keys.size() < 2) {
			return;
		}
		int first = slot(String.valueOf(keys.get(0)));
		for (int i = 1; i < keys.size(); i++) {
			int current = slot(String.valueOf(keys.get(i)));
			if (current != first) {
				throw new CrossSlotException("CROSSSLOT Keys in request don't hash to the same slot（"
						+ keys.get(0) + " slot=" + first + " / " + keys.get(i) + " slot=" + current + "）");
			}
		}
	}

	static final class CrossSlotException extends RuntimeException {

		CrossSlotException(String message) {
			super(message);
		}

	}

	// ── 取证辅助 ────────────────────────────────────────────────────────────

	List<String> list(String key) {
		List<String> list = this.lists.get(key);
		return list == null ? List.of() : List.copyOf(list);
	}

	Set<String> set(String key) {
		Set<String> members = this.sets.get(key);
		return members == null ? Set.of() : Set.copyOf(members);
	}

	boolean hasKey(String key) {
		return this.lists.containsKey(key) || this.sets.containsKey(key);
	}

	Duration expiry(String key) {
		return this.expiries.get(key);
	}

	void resetCounters() {
		this.scriptCalls.set(0);
		this.stageWrites.set(0);
		this.pushes.set(0);
		this.expires.set(0);
		this.renames.set(0);
		this.deletes.set(0);
		this.indexAdds.set(0);
		this.indexRemoves.set(0);
		this.renameSources.clear();
		this.deletedKeys.clear();
		this.lastStageKey = null;
		this.lastRenameSource = null;
		this.lastRenameTarget = null;
		this.lastScriptBody = null;
		this.lastScriptKeys = List.of();
		this.lastDeletedKeys = List.of();
	}

	// ── 内部 ────────────────────────────────────────────────────────────────

	private List<String> mutableList(String key) {
		return this.lists.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>());
	}

	private Set<String> mutableSet(String key) {
		return this.sets.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
	}

	private boolean remove(String key) {
		boolean existed = this.lists.remove(key) != null;
		existed = this.sets.remove(key) != null || existed;
		existed = this.values.remove(key) != null || existed;
		this.expiries.remove(key);
		return existed;
	}

	/** Mockito varargs 可能打包成数组，也可能展开成多个实参；从 {@code from} 起摊平。 */
	private static Object[] tail(Object[] raw, int from) {
		List<Object> out = new ArrayList<>();
		for (int i = from; i < raw.length; i++) {
			if (raw[i] instanceof Object[] packed) {
				out.addAll(List.of(packed));
			}
			else {
				out.add(raw[i]);
			}
		}
		return out.toArray();
	}

}
