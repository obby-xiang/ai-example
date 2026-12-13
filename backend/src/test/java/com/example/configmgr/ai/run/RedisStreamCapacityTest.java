package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 事件日志的<b>按字节容量治理</b>（Redis 容量专项 A）。
 *
 * <h2>问题</h2>
 * {@code ai:xevents} 此前只有条数预算（{@code MAXLEN ~ 6000}）：单帧上限 64KB ⇒ 单轮最坏
 * 6000 × 64KB ≈ 384MB；{@code noeviction} 下触顶会让 <b>所有</b> AI 写入失败（连同别的 run 与
 * 会话记忆）。Redis 5.0 / Cluster 都没有"按字节裁剪 Stream"（{@code XTRIM} 只按条数/ID），
 * 真按字节治理需要额外协议（{@code MEMORY USAGE} 采样 + 动态裁剪），本批不引入。
 *
 * <h2>本批的保守等效口径</h2>
 * {@code 有效窗口 = clamp(byte-budget / (本轮观察到的最大帧载荷 + 每条约 256B 开销), 下限 256, 条数窗口 6000)}
 * —— 每一条落档记录都 ≤ 观察到的最大载荷 + 开销，故"窗口 × 每条上界 ≤ 预算"可证；
 * 最大载荷取<b>本轮观察到的</b>（不是配置的 64KB 上界），因此小帧的正常轮次仍保留 6000 条窗口
 * （既有回放深度不变），只有真出现大帧的轮次才收窄。
 *
 * <h2>可观测（降级计数 + WARN）</h2>
 * <ul>
 * <li>{@code c1.streamByteCap}：字节预算成为实际约束（窗口从条数窗口收窄）；</li>
 * <li>{@code c1.streamByteFloor}：预算连下限窗口都撑不住（帧大于"预算/下限"）——保守界不可兑现，
 * 必须显式可见而不是静默超预算；</li>
 * <li>{@code c1.streamReplayGap}：读侧 {@code afterSeq} 落在被裁掉的区间（本次回放跳过了一段）。</li>
 * </ul>
 */
@ExtendWith(OutputCaptureExtension.class)
class RedisStreamCapacityTest {

	private static final String RUN_ID = TestRunIds.of("conv-capacity", "capacity");

	private static final ObjectMapper MAPPER = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	/** 与 {@link RedisFrameStore#ENTRY_OVERHEAD_BYTES} 同口径（断言里的算式显式写出来）。 */
	private static final long OVERHEAD = 256L;

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	// ── 预算边界（纯函数口径） ────────────────────────────────────────────────

	/**
	 * 边界 = 预算 ÷ (载荷 + 开销) 的整除点：多 1 字节就少一档。
	 *
	 * <p>kill：把 {@code windowForPayload} 改成"... + 1"或忽略开销 ⇒ 本用例的 1000/997 变红。
	 */
	@Test
	void windowIsBudgetDividedByPerEntryUpperBound() {
		this.properties.getStream().setByteBudget(400_000L);
		RedisFrameStore store = store(6000);

		assertThat(store.windowForPayload(144L)).as("(144 + 256) = 400 ⇒ 400000 / 400 = 1000").isEqualTo(1000);
		assertThat(store.windowForPayload(145L)).as("多 1 字节载荷就少一档（保守按每帧上界算）").isEqualTo(997);
	}

	/** 小帧不放大条数窗口；大帧收窄；超出预算只能保住下限窗口。 */
	@Test
	void windowIsClampedToTheCountWindowAndToTheFloor() {
		RedisFrameStore wide = store(6000);
		assertThat(wide.windowForPayload(100L)).as("默认预算 64MiB 下小帧仍保留条数窗口 6000")
			.isEqualTo(RedisFrameStore.STREAM_WINDOW);

		this.properties.getStream().setByteBudget(400_000L);
		RedisFrameStore tiny = store(6000);
		assertThat(tiny.windowForPayload(400_000L)).as("预算撑不住一帧 ⇒ 落到下限窗口（并计数，见下）")
			.isEqualTo(RedisFrameStore.MIN_WINDOW);

		RedisFrameStore smallCountWindow = store(8);
		assertThat(smallCountWindow.windowForPayload(400_000L)).as("下限不得把条数窗口放大（8 就是 8）")
			.isEqualTo(8);
	}

	/** {@code byte-budget = 0} = 关闭字节治理：只按条数窗口（显式逃生门，不静默变成"没有上限"）。 */
	@Test
	void zeroBudgetDisablesTheByteGovernance() {
		this.properties.getStream().setByteBudget(0L);
		RedisFrameStore store = store(6000);

		assertThat(store.windowForPayload(4L * 1024 * 1024)).isEqualTo(RedisFrameStore.STREAM_WINDOW);
		assertThat(store.windowForPayload(0L)).isEqualTo(RedisFrameStore.STREAM_WINDOW);
	}

	// ── 超限行为可观测 + 活跃 run 不误清 ─────────────────────────────────────

	/**
	 * 字节预算成为实际约束时：<b>快照边界</b>把流精确裁到"预算/每条上界"，
	 * <b>最新帧与号空间都保留</b>（活跃轮不被清空），且降级计数 + WARN（每轮一次）可见。
	 *
	 * <p>现行契约：{@code delta} 是快照未覆盖的<b>唯一可恢复尾部</b>，落档时<b>不裁剪</b>
	 * （近似 {@code MAXLEN ~} 只在真空流首帧上出现，{@code XTRIM '=' 窗口} 只随快照候选被接受发生）。
	 * 因此"流被裁到窗口"这件事只能由边界帧触发 —— 本用例据此断言裁剪点、窗口口径与可观测面。
	 */
	@Test
	void byteCapTrimsTheStreamAtTheSnapshotBoundaryAndKeepsTheNewestFrames(CapturedOutput output) {
		String text = "x".repeat(400);
		long payload = payloadBytes(1500L, text);
		// 让"预算/每条上界"恰好落在 1000 附近且远小于条数窗口 2000
		this.properties.getStream().setByteBudget(1000L * (payload + OVERHEAD));
		RedisFrameStore store = store(2000);
		int expectedWindow = store.windowForPayload(payload);
		assertThat(expectedWindow).as("前置：字节预算确实比条数窗口更紧").isLessThan(2000);

		long before = RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_CAP);
		long trimmedBefore = RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED);
		for (int i = 1; i <= 1500; i++) {
			nextAndAppend(store, text);
		}
		assertThat(this.fake.stream(store.streamKey(RUN_ID)))
			.as("无检查点请求时 store 不裁剪 delta 尾部（阈值检查点由 emitter 触发，接受后才 XTRIM）").hasSize(1500);

		// 边界帧带快照候选：帧归档、快照与版本同拍推进后才允许精确裁剪。
		FrameStore.AppendResult boundary = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, "kind", "text"), payloadFactory(), candidate(1L), -1L);
		assertThat(boundary.seq()).as("边界帧正常归档").isEqualTo(1501L);

		assertThat(this.fake.stream(store.streamKey(RUN_ID))).as("边界快照覆盖后按字节预算推导出的窗口精确裁剪")
			.hasSize(expectedWindow);
		assertThat(store.lastSeq(RUN_ID)).as("裁剪不影响号空间（下一个号继续往前）").isEqualTo(1501L);
		List<Map<String, Object>> replayed = store.readFrom(RUN_ID, 0L, 0);
		assertThat(replayed).as("回放拿到的是最新窗口，末帧不丢").hasSize(expectedWindow);
		assertThat(seqs(replayed).getLast()).isEqualTo(1501L);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_CAP))
			.as("窗口被收窄是轮级事实：每 run 只记一次（不按帧数放大）").isEqualTo(before + 1);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED))
			.as("边界快照被接受后真的裁了一次").isEqualTo(trimmedBefore + 1);
		assertThat(occurrences(output.getAll(), "replay window narrowed"))
			.as("收窄日志每轮只吼一次").isEqualTo(1);
		assertThat(output.getAll()).as("真实裁剪必须带条数/窗口/低水位证据")
			.contains("event log trimmed runId=" + RUN_ID)
			.contains("trimmedEntries=")
			.contains("window=")
			.contains("lowWater=")
			.contains("earlier frames no longer replayable");
	}

	/**
	 * <b>未裁剪不得误报</b>：字节预算把窗口收窄，但 delta 尾部既没到窗口也没有快照检查点
	 * ⇒ 本次落档<b>没有</b> XTRIM，不得计 `streamTrimmed`，也不得声称"earlier frames no longer
	 * replayable"；收窄本身每 run 只记一次。
	 */
	@Test
	void narrowedWindowWithoutTrimNeverReportsTrimOrUnreplayable(CapturedOutput output) {
		String text = "n".repeat(400);
		long payload = payloadBytes(1500L, text);
		this.properties.getStream().setByteBudget(1000L * (payload + OVERHEAD));
		RedisFrameStore store = store(2000);

		long narrowedBefore = RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_CAP);
		long trimmedBefore = RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED);
		for (int i = 1; i <= 200; i++) {
			nextAndAppend(store, text);
		}

		assertThat(this.fake.stream(store.streamKey(RUN_ID))).as("未到窗口：一条都不裁").hasSize(200);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED))
			.as("没有 XTRIM 就不得计真实裁剪").isEqualTo(trimmedBefore);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_CAP))
			.as("窗口被收窄只记一次（每 run 一次，不按帧数放大）").isEqualTo(narrowedBefore + 1);
		assertThat(output.getAll()).contains("replay window narrowed");
		assertThat(output.getAll()).as("未裁剪不得声称已有区间不可回放")
			.doesNotContain("earlier frames no longer replayable");
		assertThat(output.getAll()).as("未裁剪不得出现 'trimmed by byte budget' 诱导文案")
			.doesNotContain("trimmed by byte budget");
	}

	/**
	 * 预算连下限窗口都撑不住（单帧 &gt; 预算/下限）：窗口落到下限（保证还有可回放窗口），
	 * 但<b>必须显式可观测</b> —— 否则"保守界"就成了静默超预算。
	 */
	@Test
	void budgetBelowTheFloorWindowIsReportedInsteadOfSilentlyIgnored(CapturedOutput output) {
		this.properties.getStream().setByteBudget(1_000L);
		RedisFrameStore store = store(6000);
		Map<String, Object> huge = frame("delta", 1L, "text", "y".repeat(100_000));
		long before = RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_FLOOR);

		assertThatCode(() -> store.append(RUN_ID, huge)).doesNotThrowAnyException();

		assertThat(store.windowForPayload(100_000L)).as("下限窗口兜住可回放性").isEqualTo(RedisFrameStore.MIN_WINDOW);
		assertThat(this.fake.stream(store.streamKey(RUN_ID))).as("帧本身不丢（裁剪不裁掉仅有的那条）").hasSize(1);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_BYTE_FLOOR))
			.as("撑不住预算必须计数（运维据 /health 调整 byte-budget 或 max-frame-bytes）").isGreaterThan(before);
		assertThat(output.getAll()).contains("byte budget below minimum window").contains(RUN_ID);
	}

	/**
	 * 读侧：{@code afterSeq} 落在<b>真实裁剪</b>掉的区间 ⇒ 本次回放确实跳过了一段，必须计数
	 * （不是"没有新帧"）。
	 *
	 * <p>裁剪只发生在快照边界（未覆盖尾部必须保留），因此先写 1500 条 delta，再由边界帧触发精确裁剪。
	 */
	@Test
	void replayBelowTheSurvivingWindowIsMarkedAsAGap() {
		String text = "z".repeat(400);
		long payload = payloadBytes(1500L, text);
		this.properties.getStream().setByteBudget(1000L * (payload + OVERHEAD));
		RedisFrameStore store = store(2000);
		int window = store.windowForPayload(payload);
		for (int i = 1; i <= 1500; i++) {
			nextAndAppend(store, text);
		}
		long boundarySeq = store.appendAndAllocateSeq(RUN_ID, frame("message_end", 0L, "kind", "text"),
				payloadFactory(), candidate(1L), -1L).seq();
		long firstSurviving = boundarySeq - window + 1L;

		long before = RedisDegradation.count(RedisDegradation.C1_STREAM_REPLAY_GAP);
		assertThat(seqs(store.readFrom(RUN_ID, firstSurviving - 2L, 0))).as("落后读者拿到幸存窗口")
			.first().isEqualTo(firstSurviving);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_REPLAY_GAP))
			.as("回放跳过了一段就必须计数（不许把缺口当'没有新帧'）").isEqualTo(before + 1);

		assertThat(seqs(store.readFrom(RUN_ID, firstSurviving, 0))).hasSize(window - 1);
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_REPLAY_GAP))
			.as("没有跳过就不计数（计数含义 = 本次回放有缺口）").isEqualTo(before + 1);
	}

	/**
	 * Redis 5.0 读语义不破：读侧仍用<b>闭区间</b> {@code <from+1>-0}（替身按 5.0 拒绝排他下限）。
	 *
	 * <p>同时钉住现行写侧口径：{@code delta} 是快照未覆盖的尾部，<b>不</b>按
	 * {@code MAXLEN ~ 窗口} 近似裁剪（近似冗余参数对 delta-only 流已不产生裁剪）。
	 */
	@Test
	void inclusiveReadRangeIsPreservedAndDeltaFramesAreNeverApproximatelyTrimmed() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.retainExtra = 3;
		String text = "w".repeat(400);
		long payload = payloadBytes(1500L, text);
		this.properties.getStream().setByteBudget(1000L * (payload + OVERHEAD));
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 2000);
		int window = store.windowForPayload(payload);
		for (int i = 1; i <= 1500; i++) {
			nextAndAppend(store, text);
		}

		assertThat(redis.stream(store.streamKey(RUN_ID))).as("无检查点请求时 store 不裁剪 delta 尾部（未被近似 MAXLEN 裁掉）")
			.hasSize(1500);
		List<Long> replayed = seqs(store.readFrom(RUN_ID, 0L, 0));
		assertThat(replayed).as("读侧夹到同一个窗口，且 5.0 闭区间可读（排他下限会被替身拒绝）")
			.hasSize(window).first().isEqualTo(1500L - window + 1L);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	/** 快照候选里的号占位（18 位数字，≥ 任何真实号；与生产 {@code newSeqPlaceholder()} 同口径）。 */
	private static final long PLACEHOLDER = 987_654_321_098_765_432L;

	private FakeFrameRedis fake;

	private RedisFrameStore store(int countWindow) {
		this.fake = new FakeFrameRedis();
		this.fake.seedLeaseLessSnapshot(RUN_ID);
		return new RedisFrameStore(this.fake.redis, this.properties, countWindow);
	}

	private long nextAndAppend(RedisFrameStore store, String text) {
		long seq = store.nextSeq(RUN_ID);
		store.append(RUN_ID, frame("delta", seq, "text", text));
		return seq;
	}

	/** 落档负载工厂：与生产同口径（号由实现注入，这里只序列化）。 */
	private static FrameStore.PayloadFactory payloadFactory() {
		return frame -> {
			try {
				return MAPPER.writeValueAsBytes(frame);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		};
	}

	/** 边界帧的快照候选：{@code coveredSeq} 用占位号，脚本把最终归档号替换后同拍写入。 */
	private static FrameStore.SnapshotCandidate candidate(long version) {
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER
				+ "\",\"snapshotVersion\":\"" + version + "\"}";
		return new FrameStore.SnapshotCandidate(PLACEHOLDER, json, version);
	}

	private static Map<String, Object> frame(String type, long seq, String key, Object value) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("seq", seq);
		frame.put("atMs", 1_700_000_000_000L);
		if (key != null) {
			frame.put(key, value);
		}
		return frame;
	}

	/** 落档载荷的字节数（{@code RedisFrameStore} 写进 Stream 的正是这份 JSON）。 */
	private static long payloadBytes(long seq, String text) {
		try {
			return MAPPER.writeValueAsBytes(frame("delta", seq, "text", text)).length;
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** 归档帧的 {@code seq}：线上 long 字段按十进制字符串序列化，读回时两种形态都要认。 */
	private static List<Long> seqs(List<Map<String, Object>> frames) {
		List<Long> out = new ArrayList<>();
		for (Map<String, Object> frame : frames) {
			Long seq = com.example.configmgr.common.jackson.JsonValues.longValueExact(frame.get("seq"));
			if (seq != null) {
				out.add(seq);
			}
		}
		return out;
	}

	private static int occurrences(String haystack, String needle) {
		int count = 0;
		int index = haystack.indexOf(needle);
		while (index >= 0) {
			count++;
			index = haystack.indexOf(needle, index + needle.length());
		}
		return count;
	}

}
