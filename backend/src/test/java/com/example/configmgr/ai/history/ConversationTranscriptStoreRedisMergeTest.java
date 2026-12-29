package com.example.configmgr.ai.history;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Redis 执行 {@code TRANSCRIPT_CANONICAL_UPSERT_FENCED}：APPROVED/running 状态更新时，
 * start_review 已写入 {@code preflight.submission} 的权威复核人不得被后写的不含 submission 的
 * 状态载荷覆盖丢失。
 */
class ConversationTranscriptStoreRedisMergeTest {

	private static final String HOST = "127.0.0.1";

	private static final int PORT = 6379;

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private LettuceConnectionFactory factory;

	private StringRedisTemplate redis;

	private ConversationTranscriptStore store;

	private String sessionId;

	@BeforeEach
	void setUp() {
		this.factory = new LettuceConnectionFactory(HOST, PORT);
		this.factory.afterPropertiesSet();
		this.factory.start();
		this.redis = new StringRedisTemplate(this.factory);
		this.redis.afterPropertiesSet();
		this.store = new ConversationTranscriptStore(this.redis, Duration.ofHours(1));
		this.sessionId = String.valueOf(Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000_000L) + 1_000_000L);
	}

	@AfterEach
	void tearDown() {
		if (this.redis != null) {
			this.redis.delete(List.of(
					ConversationTranscriptStore.dataKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.orderKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.metaKey(this.sessionId, TENANT, USER),
					ConversationTranscriptStore.truncatedKey(this.sessionId, TENANT, USER)));
		}
		if (this.factory != null) {
			this.factory.destroy();
		}
	}

	@Test
	void approvedRunningAndTerminalMergesRetainStartReviewSubmission() {
		Map<String, Object> withSubmission = Map.of(
				"target", Map.of("review", Map.of("taskId", "3", "precheckJobId", "41")),
				"impact", "批准后把当前任务提交给所选复核人。",
				"submission", Map.of("reviewerId", "102"));
		Map<String, Object> withoutSubmission = Map.of(
				"target", Map.of("review", Map.of("taskId", "3", "precheckJobId", "41")),
				"impact", "批准后把当前任务提交给所选复核人。");

		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("APPROVED", 10L, withSubmission)), 1L)).isTrue();
		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("APPROVED", 20L, withoutSubmission)), 1L)).isTrue();
		assertThat(submissionReviewerId()).as("同一 APPROVED/运行中状态更新不得丢 submission").isEqualTo("102");

		assertThat(this.store.isAppended(this.sessionId, TENANT, USER,
				List.of(reviewAssistant("EXECUTED", 30L, withoutSubmission)), 1L)).isTrue();
		assertThat(submissionReviewerId()).as("终态更新同样保留已受理选择").isEqualTo("102");
	}

	private TranscriptEntry reviewAssistant(String status, long atMs, Map<String, Object> preflight) {
		List<TranscriptEntry.ToolCallView> calls = List.of(
				new TranscriptEntry.ToolCallView("sr-1", "function", "start_review", "{}"));
		Map<String, Object> state = new LinkedHashMap<>();
		state.put("status", status);
		state.put("kind", "CONFIRM");
		state.put("decision", "approved");
		state.put("preflight", preflight);
		return TranscriptEntries.assistant("run-sr", 1L, atMs, "", calls, Map.of("sr-1", state));
	}

	private String submissionReviewerId() {
		ConversationTranscriptStore.ReadPage page =
				this.store.readPage(this.sessionId, TENANT, USER, null, 500);
		assertThat(page.entries()).hasSize(1);
		Map<?, ?> state = (Map<?, ?>) page.entries().getFirst().toolCallStates().get("sr-1");
		Map<?, ?> preflight = (Map<?, ?>) state.get("preflight");
		Map<?, ?> submission = (Map<?, ?>) preflight.get("submission");
		return submission == null ? null : String.valueOf(submission.get("reviewerId"));
	}
}
