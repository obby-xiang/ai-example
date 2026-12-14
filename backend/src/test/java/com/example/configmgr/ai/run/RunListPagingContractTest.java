package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/ai/runs} 的分页契约（I-2）：服务端算出的 {@code nextOffset/complete} 必须穿过
 * {@link RunQueryService} 到达调用方，且即使死成员对账失败，推进量也只能依据权威 {@code nextOffset}，
 * 不能按 {@code items.size()} 猜。
 */
class RunListPagingContractTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private static final String CONVERSATION_ID = "s-paging";

	private static final String RUN_1 = TestRunIds.of(CONVERSATION_ID, "run-1");

	private static final String RUN_2 = TestRunIds.of(CONVERSATION_ID, "run-2");

	private static final String RUN_3 = TestRunIds.of(CONVERSATION_ID, "run-3");

	private static final String DEAD_RUN = TestRunIds.of(CONVERSATION_ID, "run-dead");

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final RunQueryService service = new RunQueryService(this.store,
			new CancellationRegistry(this.fake.redis, this.properties), this.properties, null);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
	}

	@AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void pagesFollowTheServerNextOffsetWithoutDuplicatesOrGaps() throws Exception {
		seedLiveRun(RUN_1, 1_000L);
		seedLiveRun(RUN_2, 2_000L);
		seedLiveRun(RUN_3, 3_000L);

		RunQueryService.RunPage first = this.service.listRuns(0L, 2);

		assertThat(first.items()).extracting(item -> item.get("runId")).containsExactly(RUN_1, RUN_2);
		assertThat(first.items()).extracting(item -> item.get("conversationId"))
			.containsExactly(CONVERSATION_ID, CONVERSATION_ID);
		assertThat(first.offset()).isZero();
		assertThat(first.limit()).isEqualTo(2);
		assertThat(first.nextOffset()).isEqualTo(2L);
		assertThat(first.complete()).isFalse();

		RunQueryService.RunPage second = this.service.listRuns(first.nextOffset(), 2);

		assertThat(second.items()).extracting(item -> item.get("runId")).containsExactly(RUN_3);
		assertThat(second.offset()).isEqualTo(2L);
		assertThat(second.nextOffset()).isEqualTo(3L);
		assertThat(second.complete()).isTrue();
	}

	/**
	 * 对账失败时死成员留在索引里、也不产生列表项：{@code items.size()} 会小于推进量。
	 * 调用方若按条目数续页会重读同一片区间；按服务端 {@code nextOffset} 才能继续。
	 */
	@Test
	void reconcileFailureStillAdvancesByTheAuthoritativeNextOffset() throws Exception {
		seedLiveRun(RUN_1, 1_000L);
		seedListMember(DEAD_RUN, 2_000L);
		seedLiveRun(RUN_3, 3_000L);
		when(this.fake.redis.hasKey(anyString())).thenThrow(new IllegalStateException("reconcile unavailable"));

		RunQueryService.RunPage first = this.service.listRuns(0L, 2);

		assertThat(first.items()).as("死成员没有快照，不产生列表项").extracting(item -> item.get("runId"))
			.containsExactly(RUN_1);
		assertThat(first.nextOffset()).as("推进量按读取的索引区间，不按条目数").isEqualTo(2L);
		assertThat(first.complete()).isFalse();

		RunQueryService.RunPage second = this.service.listRuns(first.nextOffset(), 2);

		assertThat(second.items()).extracting(item -> item.get("runId")).containsExactly(RUN_3);
		assertThat(second.complete()).isTrue();
	}

	/**
	 * 死成员判活必须查<b>会话槽键形</b>（{@code ai:run:{c:<cid>}:<runId>} /
	 * {@code ai:runstate:{c:<cid>}:<runId>}），不得退回裸 runId 或旧身份 tag。
	 */
	@Test
	void deadMemberCheckUsesConversationKeys() throws Exception {
		seedLiveRun(RUN_1, 1_000L);
		seedListMember(DEAD_RUN, 2_000L);

		RunQueryService.RunPage page = this.service.listRuns(0L, 64);

		assertThat(page.items()).extracting(item -> item.get("runId")).containsExactly(RUN_1);
		verify(this.fake.redis, atLeastOnce()).hasKey(RunStore.runScopedKey(RunStore.RUN_PREFIX, DEAD_RUN));
		verify(this.fake.redis, atLeastOnce()).hasKey(RunStore.runScopedKey(RunStore.RUN_STATE_PREFIX, DEAD_RUN));
		assertThat(RunStore.runScopedKey(RunStore.RUN_PREFIX, DEAD_RUN))
			.as("死成员判活使用会话槽键").isEqualTo("ai:run:{c:" + CONVERSATION_ID + "}:" + DEAD_RUN);
		assertThat(this.fake.zsetsByKey.get(RunStore.RUN_LIST_INDEX_PREFIX + TENANT + ":" + USER))
			.as("无会话槽快照的死成员已摘除").doesNotContainKey(DEAD_RUN);
	}

	/**
	 * 对账成功：死成员从索引摘除，推进量扣掉摘除数；items 只含真实轮次。
	 */
	@Test
	void successfulReconcileRemovesTheDeadMemberFromTheAdvance() throws Exception {
		seedLiveRun(RUN_1, 1_000L);
		seedListMember(DEAD_RUN, 2_000L);

		RunQueryService.RunPage page = this.service.listRuns(0L, 64);

		assertThat(page.items()).extracting(item -> item.get("runId")).containsExactly(RUN_1);
		assertThat(page.nextOffset()).isEqualTo(1L);
		assertThat(page.complete()).isTrue();
		assertThat(this.fake.zsetsByKey.get(RunStore.RUN_LIST_INDEX_PREFIX + TENANT + ":" + USER))
			.as("死成员已从索引摘除").doesNotContainKey(DEAD_RUN);
	}

	@Test
	void hugeOffsetReturnsAnEmptyTerminalPage() {
		RunQueryService.RunPage page = this.service.listRuns(Long.MAX_VALUE, 64);

		assertThat(page.items()).isEmpty();
		assertThat(page.offset()).isEqualTo(Long.MAX_VALUE);
		assertThat(page.complete()).isTrue();
	}

	/**
	 * 服务端投影缺失（{@code items = null}）时契约仍是不可变空表，JSON 序列化为 {@code []}；
	 * 非 null 源列表只做防御复制，之后改源不影响页对象。
	 */
	@Test
	void nullItemsBecomeAnImmutableEmptyList() throws Exception {
		List<Map<String, Object>> source = new ArrayList<>();
		source.add(Map.of("runId", "run-1"));
		RunQueryService.RunPage page = new RunQueryService.RunPage(source, 0L, 20, 1L, true);
		RunQueryService.RunPage empty = new RunQueryService.RunPage(null, 0L, 20, 0L, true);

		source.add(Map.of("runId", "run-2"));

		assertThat(page.items()).as("源列表隔离").containsExactly(Map.of("runId", "run-1"));
		assertThat(empty.items()).as("null items ⇒ 不可变空表").isEmpty();
		assertThatThrownBy(() -> empty.items().add(Map.of()))
			.isInstanceOf(UnsupportedOperationException.class);
		assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(empty)).contains("\"items\":[]");
	}

	private void seedLiveRun(String runId, long updatedAtMs) throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(CONVERSATION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setUpdatedAtMs(updatedAtMs);
		this.fake.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId),
				AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		seedListMember(runId, updatedAtMs);
	}

	private void seedListMember(String runId, long score) {
		this.fake.zsetsByKey
			.computeIfAbsent(RunStore.RUN_LIST_INDEX_PREFIX + TENANT + ":" + USER,
					ignored -> new ConcurrentHashMap<>())
			.put(runId, (double) score);
	}

}
