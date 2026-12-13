package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 边界帧的原子物化：XADD 与 {@code ai:uisnap}/{@code ai:uiver} 同一脚本推进，
 * 归档失败不留下快照，快照覆盖边界才允许精确裁剪，未覆盖尾部绝不裁剪。
 */
class RedisFrameStoreUiSnapshotAtomicTest {

	private static final String RUN_ID = TestRunIds.of("conv-snap-atomic", "snap-atomic");

	private static final long PLACEHOLDER = 987_654_321_098_765_432L;

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void setUp() {
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void boundaryAppendWritesSnapshotAndVersionWithFinalSeq() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);

		Map<String, Object> frame = frame("start", 0L, Map.of("sessionId", "s-1"));

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(),
				candidate(3L), -1L);
		assertThat(result.seq()).as("边界帧正常归档").isGreaterThan(0L);
		String snapshotJson = redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
		assertThat(snapshotJson).as("同一脚本写入快照").isNotNull();
		assertThat(snapshotJson).contains("\"coveredSeq\":\"" + result.seq() + "\"");
		assertThat(snapshotJson).doesNotContain(String.valueOf(PLACEHOLDER));
		assertThat(redis.counters.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID)))
			.as("版本与快照同拍推进").isEqualTo(3L);
		assertThat(redis.expiry(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID)))
			.as("快照与会话同 TTL").isNotNull();
	}

	@Test
	void failedAppendLeavesSnapshotAndVersionUntouched() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		redis.failXadd = true;
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);

		Map<String, Object> frame = frame("start", 0L, Map.of("sessionId", "s-1"));

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(),
				candidate(3L), -1L);

		assertThat(result.seq()).as("归档失败不得交付").isZero();
		assertThat(redis.rawValues).as("归档失败不得留下快照").doesNotContainKey(
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
		assertThat(redis.counters).as("归档失败不得推进版本").doesNotContainKey(
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID));
	}

	@Test
	void deltaPressureDoesNotTrimUncoveredFrames() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 3);
		seedSnapshot(redis, 1L, 1L);

		for (int i = 0; i < 6; i++) {
			long seq = store.nextSeq(RUN_ID);
			store.append(RUN_ID, frame("delta", seq, Map.of("text", "t")));
		}

		assertThat(redis.stream(store.streamKey(RUN_ID)))
			.as("delta 不物化，也不得按近似 MAXLEN 裁掉未覆盖帧").hasSize(6);
	}

	@Test
	void boundaryTrimKeepsUncoveredTailAndRecordsRealWatermark() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 3);
		seedSnapshot(redis, 1L, 1L);
		long seq = 1L;
		for (int i = 0; i < 5; i++) {
			seq = store.nextSeq(RUN_ID);
			store.append(RUN_ID, frame("delta", seq, Map.of("text", "t")));
		}
		assertThat(redis.stream(store.streamKey(RUN_ID)))
			.as("delta 压在窗口之上也不裁剪").hasSize(5);

		Map<String, Object> boundary = frame("message_end", 0L, Map.of("kind", "text"));
		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, boundary, payloadFactory(),
				candidate(2L), -1L);
		long boundarySeq = result.seq();

		List<Map<byte[], byte[]>> stream = redis.stream(store.streamKey(RUN_ID));
		assertThat(stream).as("边界覆盖后精确裁到窗口").hasSize(3);
		assertThat(redis.counters.get(store.trimKey(RUN_ID)))
			.as("xtrim 低水位必须是真实幸存首条").isEqualTo(boundarySeq - 2L);
	}

	/**
	 * 候选版本不高于已存快照（旧快照）时，真实/Fake 脚本都在<b>序号分配与 XADD 之前</b>拒绝：
	 * boundary 帧不落档、Stream/快照/版本/seq/ack/裁剪水位全部零推进，未覆盖尾部原样保留。
	 */
	@Test
	void staleSnapshotCandidateIsRejectedBeforeXaddWithoutTrimmingUncoveredFrames() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 3);
		seedSnapshot(redis, 1L, 5L);
		for (int i = 0; i < 5; i++) {
			long seq = store.nextSeq(RUN_ID);
			store.append(RUN_ID, frame("delta", seq, Map.of("text", "t")));
		}
		long boundary = store.nextSeq(RUN_ID);
		long streamBefore = redis.stream(store.streamKey(RUN_ID)).size();
		Map<String, Object> stale = frame("message_end", boundary, Map.of("kind", "text"));
		String ackKey = RunStore.runScopedKey(RedisFrameStore.ACK_PREFIX, RUN_ID);
		long acksBefore = redis.acks.keySet().stream().filter(key -> key.startsWith(ackKey)).count();

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, stale, payloadFactory(),
				candidate(5L), -1L);

		assertThat(result.outcome()).as("stale 候选整次拒绝，boundary 未归档")
			.isEqualTo(FrameStore.AppendOutcome.SNAPSHOT_REJECTED);
		assertThat(result.seq()).isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID)))
			.as("旧快照未覆盖尾部，候选未获胜 ⇒ 不 XADD、不裁剪").hasSize((int) streamBefore);
		assertThat(redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID)))
			.as("旧快照保持原样").contains("\"coveredSeq\":\"1\"");
		assertThat(redis.counters.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID)))
			.as("快照版本不推进").isEqualTo(5L);
		assertThat(redis.counters).as("不得产生 XTRIM 水位")
			.doesNotContainKey(store.trimKey(RUN_ID));
		assertThat(redis.acks.keySet().stream().filter(key -> key.startsWith(ackKey)).count())
			.as("不得新增 ack（既有 ack 原样保留）").isEqualTo(acksBefore);

		FrameStore.AppendResult next = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, Map.of("kind", "text")), payloadFactory(), candidate(6L), -1L);
		assertThat(next.outcome()).as("更高版本合法候选仍可继续").isEqualTo(FrameStore.AppendOutcome.APPENDED);
		assertThat(next.snapshotAccepted()).isTrue();
		assertThat(redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID)))
			.as("合法候选推进权威快照").contains("\"coveredSeq\":\"" + next.seq() + "\"");
	}

	/** SET 失败必须补偿掉刚归档的帧与 ack，绝不留“已归档无快照”的成功交付。 */
	@Test
	void setFailureRollsBackArchivedFrameAndSnapshot() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		redis.failSnapshotSet = true;
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		Map<String, Object> frame = frame("start", 0L, Map.of("sessionId", "s-1"));

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(),
				candidate(3L), -1L);

		assertThat(result.seq()).as("快照失败不得成功交付").isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("XADD 必须被精确补偿").isEmpty();
		assertThat(redis.rawValues).doesNotContainKey(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
		assertThat(redis.counters).doesNotContainKey(
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID));
	}

	/** 补偿 XDEL 也失败：仍必须明确失败，不得宣称成功（Redis 脚本不回滚，但调用方不交付）。 */
	@Test
	void failedCompensationStillFailsExplicitly() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		redis.failSnapshotSet = true;
		redis.failXdel = true;
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		Map<String, Object> frame = frame("start", 0L, Map.of("sessionId", "s-1"));

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(),
				candidate(3L), -1L);

		assertThat(result.seq()).as("补偿失败也不得成功交付").isZero();
		assertThat(redis.rawValues).doesNotContainKey(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
		assertThat(redis.counters).doesNotContainKey(
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID));
	}

	/**
	 * B1：快照 SET 成功、版本 SET 失败时必须恢复写前旧快照与版本（含 TTL），
	 * 不得无条件 DEL 旧权威；XDEL 成功与失败都不得交付、不得裁剪未覆盖尾部。
	 */
	@Test
	void versionSetFailurePreservesPreviousSnapshot() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 3);
		seedSnapshot(redis, 1L, 1L);
		String snapshotKey = RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID);
		String versionKey = RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID);
		redis.expiries.put(snapshotKey, Duration.ofSeconds(300));
		redis.expiries.put(versionKey, Duration.ofSeconds(300));
		for (int i = 0; i < 5; i++) {
			long seq = store.nextSeq(RUN_ID);
			store.append(RUN_ID, frame("delta", seq, Map.of("text", "t")));
		}
		String before = redis.rawValues.get(snapshotKey);
		Duration snapshotTtlBefore = redis.expiry(snapshotKey);
		Duration versionTtlBefore = redis.expiry(versionKey);

		redis.failSnapshotVersionSet = true;
		redis.failXdel = false;
		FrameStore.AppendResult rolledBack = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, Map.of("kind", "text")), payloadFactory(), candidate(2L), -1L);

		assertThat(rolledBack.seq()).as("版本 SET 失败不得成功交付").isZero();
		assertThat(rolledBack.snapshotFailed()).isTrue();
		assertThat(redis.rawValues.get(snapshotKey)).as("旧快照必须原样可读").isEqualTo(before);
		assertThat(redis.counters.get(versionKey)).as("旧版本必须保留").isEqualTo(1L);
		assertThat(redis.expiry(snapshotKey)).as("旧快照 TTL 语义保持").isEqualTo(snapshotTtlBefore);
		assertThat(redis.expiry(versionKey)).as("旧版本 TTL 语义保持").isEqualTo(versionTtlBefore);
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("失败不得裁剪未覆盖尾部").hasSize(5);

		redis.failXdel = true;
		FrameStore.AppendResult orphaned = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, Map.of("kind", "text")), payloadFactory(), candidate(2L), -1L);

		assertThat(orphaned.seq()).as("补偿失败也不得成功交付").isZero();
		assertThat(orphaned.snapshotFailed()).isTrue();
		assertThat(redis.rawValues.get(snapshotKey)).as("XDEL 失败也不得删除旧快照").isEqualTo(before);
		assertThat(redis.counters.get(versionKey)).as("XDEL 失败也不得删除旧版本").isEqualTo(1L);
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("孤儿尾部保留待后续吸收").hasSize(6);

		redis.failSnapshotRestore = true;
		redis.failXdel = false;
		FrameStore.AppendResult unrestored = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, Map.of("kind", "text")), payloadFactory(), candidate(2L), -1L);

		assertThat(unrestored.seq()).as("恢复失败不得成功交付").isZero();
		assertThat(unrestored.snapshotFailed()).isTrue();
	}

	/** 重试看到已归档同帧时，先修复缺失的快照/版本，再允许 IDEMPOTENT 成功。 */
	@Test
	void idempotentRetryRepairsMissingSnapshotBeforeSuccess() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		redis.skipSnapshotOnce = true;
		redis.failAppendReplyTimes = 1;
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		Map<String, Object> frame = frame("start", 0L, Map.of("sessionId", "s-1"));
		FrameStore.SnapshotCandidate candidate = candidate(3L);

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(),
				candidate, -1L);

		assertThat(result.seq()).as("同 token 重试按幂等成功").isGreaterThan(0L);
		assertThat(result.snapshotAccepted()).as("重试必须先修复快照").isTrue();
		String snapshotJson = redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
		assertThat(snapshotJson).isNotNull().contains("\"coveredSeq\":\"" + result.seq() + "\"");
		assertThat(result.seq()).isEqualTo(1L);
	}

	/** 占位数字出现在正文/参数里：无法与号字段区分 ⇒ XADD 前失败关闭，不得静默改写业务文本。 */
	@Test
	void placeholderDigitsInsideBusinessTextFailClosedBeforeAppend() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		String text = "订单号 " + PLACEHOLDER + " 必须原样保留";
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER + "\""
				+ ",\"snapshotVersion\":\"3\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}";
		FrameStore.SnapshotCandidate candidate = new FrameStore.SnapshotCandidate(PLACEHOLDER, json, 3L);

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame("start", 0L, Map.of()),
				payloadFactory(), candidate, -1L);

		assertThat(result.seq()).as("正文夹带占位必须失败关闭").isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("失败不得落帧").isEmpty();
		assertThat(redis.rawValues).as("失败不得写快照").doesNotContainKey(
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
	}

	/** 快照 UTF-8 字节超过 stream byte-budget：XADD 前失败关闭，不截断、不落帧。 */
	@Test
	void snapshotOverByteBudgetFailsBeforeAppend() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		this.properties.getStream().setByteBudget(64L);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER + "\""
				+ ",\"snapshotVersion\":\"3\",\"parts\":[{\"kind\":\"text\",\"text\":\""
				+ "长".repeat(128) + "\"}]}";

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame("start", 0L, Map.of()),
				payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, json, 3L), -1L);

		assertThat(result.seq()).isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("超限必须在 XADD 前失败").isEmpty();
		assertThat(redis.rawValues).doesNotContainKey(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
	}

	/** 快照键类型不是 string：XADD 前拒绝，不写帧。 */
	@Test
	void nonStringSnapshotKeyIsRejectedBeforeAppend() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		redis.wrongTypeSnapshotKey = true;
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame("start", 0L, Map.of()),
				payloadFactory(), candidate(3L), -1L);

		assertThat(result.seq()).isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).isEmpty();
	}

	/** I6-0：byte-budget=0 只关闭 Stream 治理，快照仍受默认兜底上限约束（构造注入小值）。 */
	@Test
	void zeroByteBudgetStillEnforcesSnapshotLimit() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		this.properties.getStream().setByteBudget(0L);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8, 64L);
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER + "\""
				+ ",\"snapshotVersion\":\"3\",\"parts\":[{\"kind\":\"text\",\"text\":\""
				+ "长".repeat(64) + "\"}]}";

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame("start", 0L, Map.of()),
				payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, json, 3L), -1L);

		assertThat(result.seq()).as("0 不得解除快照上限").isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).isEmpty();
	}

	/** I4-R：嵌套字段（preflight）同值数字无法与号字段区分 ⇒ XADD 前失败关闭，不重写任何业务文本。 */
	@Test
	void nestedPreflightPlaceholderCollisionFailsClosedBeforeAppend() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 8);
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER + "\""
				+ ",\"snapshotVersion\":\"3\",\"parts\":[{\"seq\":\"" + PLACEHOLDER
				+ "\",\"tool\":{\"preflight\":{\"seq\":\"" + PLACEHOLDER + "\"}}}]}";

		FrameStore.AppendResult result = store.appendAndAllocateSeq(RUN_ID, frame("tool_start", 0L, Map.of()),
				payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, json, 3L), -1L);

		assertThat(result.seq()).as("嵌套字段夹带占位必须失败关闭").isZero();
		assertThat(redis.stream(store.streamKey(RUN_ID))).as("失败不得落帧").isEmpty();
		assertThat(redis.rawValues).doesNotContainKey(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));
	}

	/** I3-P：新边界候选版本不高于已存快照 ⇒ XADD 前 SNAPSHOT_STALE，不归档不裁剪。 */
	@Test
	void staleNewBoundaryCandidateFailsBeforeXadd() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore store = new RedisFrameStore(redis.redis, this.properties, 3);
		store.appendAndAllocateSeq(RUN_ID, frame("start", 0L, Map.of()), payloadFactory(), candidate(1L), -1L);
		String before = redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID));

		FrameStore.AppendResult stale = store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L, Map.of("kind", "text")), payloadFactory(), candidate(1L), -1L);

		assertThat(stale.seq()).as("陈旧候选不得归档").isZero();
		assertThat(stale.snapshotFailed()).isTrue();
		assertThat(redis.stream(store.streamKey(RUN_ID))).hasSize(1);
		assertThat(redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID)))
			.as("旧快照保持原样").isEqualTo(before);
	}

	private void seedSnapshot(FakeFrameRedis redis, long coveredSeq, long version) {
		redis.rawValues.put(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID),
				"{\"coveredSeq\":\"" + coveredSeq + "\",\"snapshotVersion\":\"" + version + "\"}");
		redis.counters.put(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID), version);
	}

	private static FrameStore.SnapshotCandidate candidate(long version) {
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + PLACEHOLDER + "\""
				+ ",\"snapshotVersion\":\"" + version + "\"}";
		return new FrameStore.SnapshotCandidate(PLACEHOLDER, json, version);
	}

	private static FrameStore.PayloadFactory payloadFactory() {
		return frame -> {
			try {
				return AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(frame);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		};
	}

	private static Map<String, Object> frame(String type, long seq, Map<String, Object> extra) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1_000L);
		frame.put("seq", seq);
		frame.putAll(extra);
		return frame;
	}

}
