package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.fasterxml.jackson.core.JsonProcessingException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事件日志替身（B23L1 批① 单测）：按 run 一条 {@code seq → 帧} 有序表，取号口径与生产一致
 * （自 1 起、单调、不重），并<b>把每次调用记进共享 journal</b>——于是
 * "取号 → 落档 → 发布 → 本地扇出"的顺序成为可断言事实（顺序断言的锚点在流水，不在实现细节）。
 */
final class InMemoryFrameStore implements FrameStore {

	private final Map<String, TreeMap<Long, Map<String, Object>>> logs = new ConcurrentHashMap<>();

	private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();

	/** 共享操作流水（跨替身：{@code next:} / {@code append:} / {@code publish:} / {@code send:}）。 */
	private final List<String> journal;

	/** false = 模拟只实现 readFrom/lastSeq 的兼容实现：raw 读口不可用。 */
	private final boolean rawReadsEnabled;

	/** 原子物化写入的 UI 快照（runId → 已替换最终号的 JSON）。 */
	private final Map<String, String> uiSnapshots = new ConcurrentHashMap<>();

	/** 原子物化写入的快照版本（runId → 版本）。 */
	private final Map<String, Long> uiSnapshotVersions = new ConcurrentHashMap<>();

	/** 下一次 {@link #readFrom} 收集完帧后执行一次的钩子（I-1：在"回读"与"返回"之间落一帧）。 */
	private volatile Runnable afterReadHook;

	/** 置非空 = {@link #readFromWithStatus} 直接返回该结果（hydrate 缺段用例）。 */
	private volatile FrameStore.ReadResult forcedReadResult;

	/** 置非空 = 每次 {@link #readFromWithStatus} 前执行（hydrate 锁探针的阻塞点）。 */
	private volatile Runnable beforeReadHook;

	void forceReadResult(FrameStore.ReadResult result) {
		this.forcedReadResult = result;
	}

	void beforeRead(Runnable hook) {
		this.beforeReadHook = hook;
	}

	InMemoryFrameStore() {
		this(new CopyOnWriteArrayList<>(), true);
	}

	InMemoryFrameStore(List<String> journal) {
		this(journal, true);
	}

	InMemoryFrameStore(boolean rawReadsEnabled) {
		this(new CopyOnWriteArrayList<>(), rawReadsEnabled);
	}

	private InMemoryFrameStore(List<String> journal, boolean rawReadsEnabled) {
		this.journal = journal;
		this.rawReadsEnabled = rawReadsEnabled;
	}

	@Override
	public long nextSeq(String runId) {
		long seq = this.seqs.computeIfAbsent(runId, k -> new AtomicLong()).incrementAndGet();
		this.journal.add("next:" + runId);
		return seq;
	}

	@Override
	public void append(String runId, Map<String, Object> frame) {
		this.journal.add("append:" + runId);
		if (RunStore.HEARTBEAT_TYPE.equals(String.valueOf(frame.get("type")))) {
			return;
		}
		long seq = seqOf(frame);
		if (seq <= 0) {
			return;
		}
		log(runId).put(seq, new LinkedHashMap<>(frame));
	}

	/** 置非空 = 下一次 done 帧的原子落档直接返回该受控结局（不落档；repair 负例用）。 */
	private volatile FrameStore.AppendResult forcedTerminalResult;

	/** 置非空 = 下一次 done 帧的原子落档直接抛出该异常（repair 负例用）。 */
	private volatile RuntimeException terminalAppendFailure;

	void forceTerminalResult(FrameStore.AppendResult result) {
		this.forcedTerminalResult = result;
	}

	void failTerminalAppend(RuntimeException failure) {
		this.terminalAppendFailure = failure;
	}

	@Override
	public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
			long expectedEpoch) {
		if ("done".equals(String.valueOf(frame.get("type")))) {
			if (this.terminalAppendFailure != null) {
				throw this.terminalAppendFailure;
			}
			FrameStore.AppendResult forced = this.forcedTerminalResult;
			if (forced != null) {
				if (forced.outcome() == FrameStore.AppendOutcome.TERMINAL_IDEMPOTENT
						|| forced.outcome() == FrameStore.AppendOutcome.IDEMPOTENT) {
					// 幂等正例：受控结局表示"终帧已在归档"；替身把该帧记入日志，供 done 恰一条断言。
					frame.put("seq", nextSeq(runId));
					append(runId, frame);
				}
				return forced;
			}
		}
		long seq = nextSeq(runId);
		if (seq <= 0L) {
			return AppendResult.skipped();
		}
		frame.put("seq", seq);
		byte[] payload = payloadFactory == null ? null : payloadFactory.payload(frame);
		if (payloadFactory != null && payload == null) {
			return AppendResult.skipped();
		}
		append(runId, frame);
		return new AppendResult(seq, payload);
	}

	/** 候选快照是否被“脚本接受”（I3：false 时 emitter 不得采纳候选）。 */
	private volatile boolean acceptSnapshots = true;

	/** 测试用有效窗口（0 = 不启用 delta 检查点，与默认实现一致）。 */
	volatile int effectiveReplayWindowOverride;

	/** 收到快照候选的次数（delta 检查点用例据它断言"阈值处才物化"）。 */
	volatile int snapshotCandidateCalls;

	/**
	 * 可注入的有效回放窗口：P1 的 delta 检查点阈值来源（生产 = 字节预算收窄后的窗口）。
	 */
	@Override
	public int effectiveReplayWindow(String runId) {
		return this.effectiveReplayWindowOverride;
	}

	/**
	 * 物化快照的权威读侧：绑定后快照写回同一个 {@link InMemoryRunStore}，由它读回
	 * （与生产 Redis 快照键同语义，供新写出器 hydrate）。
	 */
	private volatile InMemoryRunStore snapshotStore;

	void bindUiSnapshotStore(InMemoryRunStore store) {
		this.snapshotStore = store;
	}

	void acceptSnapshots(boolean accept) {
		this.acceptSnapshots = accept;
	}

	/**
	 * 本替身是否实现原子物化能力（独立于“本次候选是否被接受”，供 N1 能力契约用例使用）。
	 */
	@Override
	public boolean supportsUiSnapshotMaterialization() {
		return true;
	}

	/**
	 * 边界帧原子物化：与生产脚本同语义（号替换 + 快照/版本同拍），供 emitter 物化用例断言。
	 */
	@Override
	public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
			SnapshotCandidate snapshot, long expectedEpoch) {
		this.snapshotCandidateCalls++;
		AppendResult result = appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
		if (result.seq() <= 0L || snapshot == null) {
			return result;
		}
		if (!this.acceptSnapshots) {
			return new AppendResult(result.seq(), result.payload(), result.outcome(), false, 0L);
		}
		String json = snapshot.json().replace(Long.toString(snapshot.placeholderSeq()), Long.toString(result.seq()));
		InMemoryRunStore target = this.snapshotStore;
		if (target == null) {
			this.uiSnapshots.put(runId, json);
			this.uiSnapshotVersions.put(runId, snapshot.version());
		} else {
			target.seedUiSnapshot(runId, json, snapshot.version());
		}
		return new AppendResult(result.seq(), result.payload(), result.outcome(), true, snapshot.version());
	}

	String uiSnapshot(String runId) {
		InMemoryRunStore target = this.snapshotStore;
		return target == null ? this.uiSnapshots.get(runId) : target.readUiSnapshot(runId);
	}

	Long uiSnapshotVersion(String runId) {
		InMemoryRunStore target = this.snapshotStore;
		return target == null ? this.uiSnapshotVersions.get(runId) : target.readUiSnapshotVersion(runId);
	}

	/**
	 * 直接铺一份快照（供“只 seed 归档帧”的用例补齐同源快照；读侧与物化写侧同一处）。
	 */
	void seedUiSnapshot(String runId, String json, long version) {
		InMemoryRunStore target = this.snapshotStore;
		if (target == null) {
			this.uiSnapshots.put(runId, json);
			this.uiSnapshotVersions.put(runId, version);
			return;
		}
		target.seedUiSnapshot(runId, json, version);
	}

	@Override
	public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
		Runnable hook = this.beforeReadHook;
		if (hook != null) {
			hook.run();
		}
		ReadResult forced = this.forcedReadResult;
		if (forced != null) {
			return forced;
		}
		return new ReadResult(readFrom(runId, afterSeq, limit), false, false, 0L, 0L);
	}

	@Override
	public ReadResult replayMeta(String runId, long afterSeq) {
		return new ReadResult(List.of(), false, false, 0L, 0L);
	}

	@Override
	public OptionalLong lastSeqIfKnown(String runId) {
		return OptionalLong.of(lastSeq(runId));
	}

	@Override
	public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
		return null;
	}

	@Override
	public void forget(String runId) {
	}

	@Override
	public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map.Entry<Long, Map<String, Object>> entry : log(runId).entrySet()) {
			if (entry.getKey() <= afterSeq) {
				continue;
			}
			out.add(new LinkedHashMap<>(entry.getValue()));
			if (limit > 0 && out.size() >= limit) {
				break;
			}
		}
		Runnable hook = this.afterReadHook;
		if (hook != null) {
			this.afterReadHook = null;
			hook.run();
		}
		return out;
	}

	/**
	 * 归档原文读口：把内部帧按落档同形序列化，保留 seq 与原文语义；
	 * 读取顺序与 {@link #readFrom} 一致，并复用其回读钩子。
	 */
	@Override
	public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
		if (!this.rawReadsEnabled) {
			return List.of();
		}
		List<RawFrame> out = new ArrayList<>();
		for (Map<String, Object> frame : readFrom(runId, afterSeq, limit)) {
			Object seq = frame.get("seq");
			long value = seq instanceof Number number ? number.longValue() : 0L;
			try {
				out.add(new RawFrame(value, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(frame)));
			}
			catch (JsonProcessingException ex) {
				throw new IllegalStateException("raw frame serialization failed", ex);
			}
		}
		return out;
	}

	/** 登记"下一次回读之后触发一次"的钩子（用于把 I-1 的交接窗口确定化）。 */
	void onNextRead(Runnable hook) {
		this.afterReadHook = hook;
	}

	@Override
	public long lastSeq(String runId) {
		TreeMap<Long, Map<String, Object>> log = log(runId);
		return log.isEmpty() ? 0L : log.lastKey();
	}

	/** 直接铺一段日志（"另一个实例已经写过的帧"）。 */
	@SafeVarargs
	final void seed(String runId, Map<String, Object>... frames) {
		for (Map<String, Object> frame : frames) {
			long seq = seqOf(frame);
			log(runId).put(seq, new LinkedHashMap<>(frame));
			this.seqs.computeIfAbsent(runId, k -> new AtomicLong()).updateAndGet(prev -> Math.max(prev, seq));
		}
	}

	private TreeMap<Long, Map<String, Object>> log(String runId) {
		return this.logs.computeIfAbsent(runId, k -> new TreeMap<>());
	}

	private static long seqOf(Map<String, Object> frame) {
		Object seq = frame.get("seq");
		return seq instanceof Number number ? number.longValue() : 0L;
	}

}
