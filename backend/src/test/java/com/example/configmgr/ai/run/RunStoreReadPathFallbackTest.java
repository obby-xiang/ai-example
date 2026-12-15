package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 空集合返回后的回退方向表征：活跃索引为空/不可用必须回退完整候选；pending 批次不可用必须回退逐键读；
 * 任一情形都不得把"读不到"解释成"没有数据"。
 */
class RunStoreReadPathFallbackTest {

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void activeRunIdsFallsBackToSessionRunIndexWhenActiveIndexIsEmpty() {
		String conversation = "conv-active-fallback";
		String runId = TestRunIds.of(conversation, "active-1");
		// 活跃有序索引返回空集（不可用/为空）：必须先回退会话槽 runs 索引，而不是直接判定无活跃轮
		when(this.fake.redis.opsForZSet().reverseRangeWithScores(anyString(), anyLong(), anyLong()))
				.thenReturn(Set.of());
		this.fake.zsetsByKey.put(com.example.configmgr.ai.fact.ConversationFactStore.runsKey(conversation),
				new LinkedHashMap<>(Map.of(runId, 1.0)));
		this.fake.strings.put(com.example.configmgr.ai.fact.ConversationFactStore.runCountKey(conversation), "1");
		this.fake.redis.opsForValue().set(this.store.runStateKey(runId), RunSnapshot.RUNNING,
				Duration.ofMinutes(5));

		Set<String> active = this.store.activeRunIds(conversation);

		assertThat(active).as("索引为空必须回退会话槽 runs 索引并保留活跃轮")
				.containsExactly(runId);
	}

	@Test
	void activeRunIdsUsesActiveIndexAndRemovesOnlyTerminalMembersFromIndex() {
		String conversation = "conv-active-index";
		String terminalRun = TestRunIds.of(conversation, "terminal-1");
		String activeRun = TestRunIds.of(conversation, "active-2");
		String activeKey = this.store.sessionActiveKey(conversation);
		this.fake.redis.opsForValue().set(this.store.runStateKey(terminalRun), RunSnapshot.DONE,
				Duration.ofMinutes(5));
		this.fake.redis.opsForValue().set(this.store.runStateKey(activeRun), RunSnapshot.RUNNING,
				Duration.ofMinutes(5));
		Set<ZSetOperations.TypedTuple<String>> ordered = new java.util.LinkedHashSet<>();
		ordered.add(ZSetOperations.TypedTuple.of(terminalRun, 20d));
		ordered.add(ZSetOperations.TypedTuple.of(activeRun, 10d));
		when(this.fake.redis.opsForZSet().reverseRangeWithScores(anyString(), anyLong(), anyLong()))
				.thenReturn(ordered);

		Set<String> active = this.store.activeRunIds(conversation);

		assertThat(active).as("终态成员不得保留，活跃成员保留").containsExactly(activeRun);
		verify(this.fake.redis.opsForZSet()).remove(activeKey, terminalRun);
	}

	@Test
	void activeRunIdsDegradesToEmptyWhenSessionRunIndexReadFails() {
		String conversation = "conv-active-session-index-fails";
		when(this.fake.redis.opsForZSet().reverseRangeWithScores(anyString(), anyLong(), anyLong()))
				.thenReturn(Set.of());
		this.fake.strings.put(com.example.configmgr.ai.fact.ConversationFactStore.runCountKey(conversation), "oops");

		Set<String> active = this.store.activeRunIds(conversation);

		assertThat(active).as("索引与回退都读不到时保守降级为空候选，不抛出").isEmpty();
	}

	@Test
	void pendingsFallsBackToSeparateReadsWhenPipelinedBatchIsShort() {
		String conversation = "conv-pending-fallback";
		String runId = TestRunIds.of(conversation, "pending-1");
		PendingToolCall pending = pending("call-fallback");
		this.store.putPending(runId, pending);
		// 替身未建模 pipeline：executePipelined 返回空列表（长度 < 3）→ 必须回退逐键读
		doReturn(List.of()).when(this.fake.redis).executePipelined(any(RedisCallback.class));

		List<PendingToolCall> pendings = this.store.pendings(runId);

		assertThat(pendings).extracting(PendingToolCall::getToolCallId).containsExactly("call-fallback");
	}

	@Test
	void pendingsUsesPipelinedBatchWhenAllThreeHashesArePresent() {
		String conversation = "conv-pending-batch";
		String runId = TestRunIds.of(conversation, "pending-2");
		PendingToolCall pending = pending("call-batch");
		String json;
		try {
			json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
		Map<Object, Object> pendingHash = new LinkedHashMap<>();
		pendingHash.put("call-batch", json);
		doReturn(List.of(pendingHash, Map.of(), Map.of()))
				.when(this.fake.redis).executePipelined(any(RedisCallback.class));

		List<PendingToolCall> pendings = this.store.pendings(runId);

		assertThat(pendings).extracting(PendingToolCall::getToolCallId).containsExactly("call-batch");
		verify(this.fake.redis.opsForHash(), never()).entries(anyString());
	}

	private static PendingToolCall pending(String toolCallId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}
}
