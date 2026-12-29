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
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/ai/runs} 的分页契约（I-2）：服务端算出的 {@code nextOffset/complete} 必须穿过
 * {@link ResumeService} 到达调用方，且即使死成员对账失败，推进量也只能依据权威 {@code nextOffset}，
 * 不能按 {@code items.size()} 猜。
 */
class RunListPagingContractTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final ResumeService service = new ResumeService(this.store, null, this.codec, null, null, null,
			this.properties, new CancellationRegistry(this.fake.redis, this.properties), null);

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
		seedLiveRun("run-1", 1_000L);
		seedLiveRun("run-2", 2_000L);
		seedLiveRun("run-3", 3_000L);

		ResumeService.RunPage first = this.service.listRuns(0L, 2);

		assertThat(first.items()).extracting(item -> item.get("runId")).containsExactly("run-1", "run-2");
		assertThat(first.offset()).isZero();
		assertThat(first.limit()).isEqualTo(2);
		assertThat(first.nextOffset()).isEqualTo(2L);
		assertThat(first.complete()).isFalse();

		ResumeService.RunPage second = this.service.listRuns(first.nextOffset(), 2);

		assertThat(second.items()).extracting(item -> item.get("runId")).containsExactly("run-3");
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
		seedLiveRun("run-1", 1_000L);
		seedListMember("run-dead", 2_000L);
		seedLiveRun("run-3", 3_000L);
		when(this.fake.redis.hasKey(anyString())).thenThrow(new IllegalStateException("reconcile unavailable"));

		ResumeService.RunPage first = this.service.listRuns(0L, 2);

		assertThat(first.items()).as("死成员没有快照，不产生列表项").extracting(item -> item.get("runId"))
			.containsExactly("run-1");
		assertThat(first.nextOffset()).as("推进量按读取的索引区间，不按条目数").isEqualTo(2L);
		assertThat(first.complete()).isFalse();

		ResumeService.RunPage second = this.service.listRuns(first.nextOffset(), 2);

		assertThat(second.items()).extracting(item -> item.get("runId")).containsExactly("run-3");
		assertThat(second.complete()).isTrue();
	}

	/**
	 * 快照缺失无法判定会话版本：死成员不从索引摘除、不扣减推进量；items 只含真实轮次。
	 */
	@Test
	void deadMemberWithMissingSnapshotIsNotRemovedFromTheAdvance() throws Exception {
		seedLiveRun("run-1", 1_000L);
		seedListMember("run-dead", 2_000L);

		ResumeService.RunPage page = this.service.listRuns(0L, 64);

		assertThat(page.items()).extracting(item -> item.get("runId")).containsExactly("run-1");
		assertThat(page.nextOffset()).as("未实际摘除不得扣减推进量").isEqualTo(2L);
		assertThat(page.complete()).isTrue();
		assertThat(this.fake.zsetsByKey.get(RunStore.RUN_LIST_INDEX_PREFIX + TENANT + ":" + USER))
			.as("快照缺失/版本不可判定成员不做 ZREM").containsKey("run-dead");
	}

	@Test
	void hugeOffsetReturnsAnEmptyTerminalPage() {
		ResumeService.RunPage page = this.service.listRuns(Long.MAX_VALUE, 64);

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
		ResumeService.RunPage page = new ResumeService.RunPage(source, 0L, 20, 1L, true);
		ResumeService.RunPage empty = new ResumeService.RunPage(null, 0L, 20, 0L, true);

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
		snapshot.setSessionId("s-paging");
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setMessageJson(List.of());
		snapshot.setUpdatedAtMs(updatedAtMs);
		snapshot.setLanguage("ZH");
		this.fake.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT, USER, runId),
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
