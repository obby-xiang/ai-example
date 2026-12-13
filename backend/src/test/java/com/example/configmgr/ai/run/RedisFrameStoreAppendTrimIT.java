package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>真实 Redis 上的 P0/P1 脚本验证</b>（默认 NOT_RUN，只在显式指定隔离实例端口时执行）。
 *
 * <p>运行方式（禁止 6379；必须独立 dir / save 空 / appendonly no 的隔离实例）：
 * <pre>
 * mvn -o -s maven-settings.xml -Dtest=RedisFrameStoreAppendTrimIT test -DframeStoreItRedisPort=6391
 * </pre>
 * 未指定 {@code frameStoreItRedisPort} 时整类跳过（默认 {@code mvn test} 的 includes 也不含 {@code *IT}），
 * 不把"未执行"冒充为通过。
 */
@ExtendWith(OutputCaptureExtension.class)
@EnabledIfSystemProperty(named = "frameStoreItRedisPort", matches = "\\d+")
class RedisFrameStoreAppendTrimIT {

	private static final String RUN_ID = TestRunIds.of("conv-append-trim", "append-trim-it");

	private static final int WINDOW = 8;

	private LettuceConnectionFactory connectionFactory;

	private StringRedisTemplate redis;

	private RequestContextUtils.SafeCloseable identity;

	private RedisFrameStore store;

	private AiProperties properties;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		int port = Integer.parseInt(System.getProperty("frameStoreItRedisPort"));
		assertThat(port).as("隔离实例端口（禁止共享 6379）").isNotEqualTo(6379);
		this.connectionFactory = new LettuceConnectionFactory("127.0.0.1", port);
		this.connectionFactory.afterPropertiesSet();
		this.connectionFactory.start();
		this.redis = new StringRedisTemplate(this.connectionFactory);
		this.redis.afterPropertiesSet();
		this.properties = new AiProperties();
		// 关闭字节预算：本 IT 只验证"窗口 + 检查点"的脚本事实，不掺入预算收窄。
		this.properties.getStream().setByteBudget(0L);
		this.store = new RedisFrameStore(this.redis, this.properties, WINDOW);
		// 显式 lease-less run 快照（显式号/ fence 路径需要）
		this.redis.opsForValue().set(RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN_ID),
				"{\"status\":\"RUNNING\",\"runEpoch\":\"0\"}", Duration.ofMinutes(30));
		clearKeys();
	}

	@AfterEach
	void tearDown() {
		try {
			clearKeys();
		}
		finally {
			if (this.connectionFactory != null) {
				this.connectionFactory.stop();
				this.connectionFactory.destroy();
			}
			if (this.identity != null) {
				this.identity.close();
			}
		}
	}

	private void clearKeys() {
		this.redis.delete(List.of(this.store.streamKey(RUN_ID), this.store.seqKey(RUN_ID), this.store.trimKey(RUN_ID),
				RunStore.runScopedKey(RedisFrameStore.ACK_PREFIX, RUN_ID),
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID),
				RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID)));
	}

	@Test
	void ordinaryAppendIsNotTrimmedAndDoesNotClaimUnreplayable(CapturedOutput output) {
		long trimmedBefore = RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED);

		for (int i = 0; i < 3; i++) {
			appendDelta("t" + i);
		}

		assertThat(streamIds()).as("三条都在，未裁剪").hasSize(3);
		assertThat(this.redis.opsForValue().get(this.store.trimKey(RUN_ID))).as("没有真实裁剪就没有低水位").isNull();
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED)).isEqualTo(trimmedBefore);
		assertThat(output.getAll()).doesNotContain("earlier frames no longer replayable");
	}

	@Test
	void boundaryCheckpointTrimsToWindowAndRecordsEvidence(CapturedOutput output) {
		long trimmedBefore = RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED);
		for (int i = 0; i < 12; i++) {
			appendDelta("d" + i);
		}
		assertThat(streamIds()).as("无检查点：12 条全留").hasSize(12);

		FrameStore.AppendResult boundary = this.store.appendAndAllocateSeq(RUN_ID,
				frame("message_end", 0L), payloadFactory(), candidate(1L), -1L);

		assertThat(boundary.seq()).as("边界帧归档").isEqualTo(13L);
		assertThat(this.redis.opsForValue().get(this.store.trimKey(RUN_ID))).as("低水位 = 幸存首条")
			.isEqualTo("6");
		assertThat(streamIds()).as("精确裁到窗口 8：幸存 6..13").containsExactly(
				"6-0", "7-0", "8-0", "9-0", "10-0", "11-0", "12-0", "13-0");
		assertThat(RedisDegradation.count(RedisDegradation.C1_STREAM_TRIMMED))
			.as("真实裁剪计一次").isEqualTo(trimmedBefore + 1);
		assertThat(output.getAll()).as("WARN 带裁剪条数与低水位")
			.contains("event log trimmed")
			.contains("trimmedEntries=5")
			.contains("lowWater=6")
			.contains("earlier frames no longer replayable");
	}

	@Test
	void effectiveReplayWindowMatchesTheAppendWindow() {
		int threshold = this.store.effectiveReplayWindow(RUN_ID);

		assertThat(threshold).as("阈值 = 与落档同一个窗口（关闭字节预算时 = 条数窗口）").isEqualTo(WINDOW);
		assertThat(this.store.windowForPayload(0L)).isEqualTo(WINDOW);
	}

	private void appendDelta(String text) {
		Map<String, Object> frame = frame("delta", 0L);
		frame.put("text", text);
		FrameStore.AppendResult archived = this.store.appendAndAllocateSeq(RUN_ID, frame, payloadFactory(), 0L);
		assertThat(archived.seq()).as("delta 必须归档").isGreaterThan(0L);
	}

	private List<String> streamIds() {
		List<String> ids = new ArrayList<>();
		for (Object entry : this.redis.opsForStream().range(this.store.streamKey(RUN_ID),
				org.springframework.data.domain.Range.unbounded())) {
			ids.add(((org.springframework.data.redis.connection.stream.MapRecord<?, ?, ?>) entry).getId().getValue());
		}
		return ids;
	}

	private static Map<String, Object> frame(String type, long seq) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("seq", seq);
		frame.put("atMs", 1_700_000_000_000L);
		return frame;
	}

	private static FrameStore.PayloadFactory payloadFactory() {
		return frame -> {
			try {
				return com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(frame);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		};
	}

	private static FrameStore.SnapshotCandidate candidate(long version) {
		long placeholder = 987_654_321_098_765_432L;
		String json = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"" + placeholder
				+ "\",\"snapshotVersion\":\"" + version + "\"}";
		return new FrameStore.SnapshotCandidate(placeholder, json, version);
	}

}
