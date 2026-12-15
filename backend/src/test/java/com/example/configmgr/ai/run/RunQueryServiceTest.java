package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.projection.ProjectionToolCall;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3d 读模型：{@link RunQueryService} 是列表与单轮描述的唯一实现，条目以 B3c
 * {@code RunRef(conversationId, runId)} 为读模型并显式携带 {@code conversationId}。
 */
class RunQueryServiceTest {

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private static final String CONVERSATION_A = "conv-query-a";

	private static final String CONVERSATION_B = "conv-query-b";

	private static final String RUN_A = TestRunIds.of(CONVERSATION_A, "run-a");

	private static final String RUN_B = TestRunIds.of(CONVERSATION_B, "run-b");

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final CancellationRegistry cancellations = new CancellationRegistry(this.fake.redis, this.properties);

	private final RunQueryService query = new RunQueryService(this.store, this.cancellations,
			this.properties, null);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private RunSnapshot create(String runId, String conversationId) {
		return this.store.create(runId, conversationId, AiContext.empty(), List.of(), this.codec, 7L,
				"test-model", new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId,
				"请求文本", 1_000L);
	}

	@Test
	void listAndDescribeUseSingleRunRefReadModel() {
		create(RUN_A, CONVERSATION_A);
		create(RUN_B, CONVERSATION_B);

		RunQueryService.RunPage page = this.query.listRuns(0L, 10);

		assertThat(page.items()).extracting(item -> item.get("runId")).containsExactly(RUN_A, RUN_B);
		assertThat(page.items()).extracting(item -> item.get("conversationId"))
			.containsExactly(CONVERSATION_A, CONVERSATION_B);
		assertThat(page.items()).allSatisfy(item -> {
			String runId = String.valueOf(item.get("runId"));
			assertThat(item.get("conversationId")).isEqualTo(RunIds.conversationIdOf(runId));
			assertThat(item.get("sessionId")).isEqualTo(item.get("conversationId"));
		});

		Map<String, Object> described = this.query.describe(RUN_A);
		assertThat(described).containsEntry("exists", true)
			.containsEntry("runId", RUN_A)
			.containsEntry("conversationId", CONVERSATION_A);
		Map<String, Object> snapshot = (Map<String, Object>) described.get("snapshot");
		assertThat(snapshot).containsEntry("runId", RUN_A).containsEntry("sessionId", CONVERSATION_A);
	}

	@Test
	void listPageCarriesAuthoritativeCursor() {
		create(RUN_A, CONVERSATION_A);
		create(RUN_B, CONVERSATION_B);

		RunQueryService.RunPage first = this.query.listRuns(0L, 1);

		assertThat(first.items()).hasSize(1);
		assertThat(first.offset()).isZero();
		assertThat(first.limit()).isEqualTo(1);
		assertThat(first.nextOffset()).isEqualTo(1L);
		assertThat(first.complete()).isFalse();

		RunQueryService.RunPage second = this.query.listRuns(first.nextOffset(), 1);
		assertThat(second.items()).hasSize(1);
		assertThat(second.offset()).isEqualTo(1L);
		assertThat(second.nextOffset()).isEqualTo(2L);
		assertThat(second.complete()).as("满页仍可能有下一页").isFalse();

		RunQueryService.RunPage third = this.query.listRuns(second.nextOffset(), 1);
		assertThat(third.items()).isEmpty();
		assertThat(third.complete()).isTrue();
	}

	@Test
	void describeReturnsRunRefAndOperationalKeys() {
		create(RUN_A, CONVERSATION_A);

		Map<String, Object> described = this.query.describe(RUN_A);

		assertThat(described).containsKeys("exists", "runId", "conversationId", "snapshot", "keys");
		@SuppressWarnings("unchecked")
		Map<String, Object> keys = (Map<String, Object>) described.get("keys");
		assertThat(keys).containsEntry("state", this.store.runKey(RUN_A))
			.containsEntry("pending", this.store.pendingKey(RUN_A))
			.containsEntry("lease", this.store.runLeaseKey(RUN_A))
			.containsEntry("fence", this.store.fenceKey(RUN_A));
		assertThat(this.query.describe(TestRunIds.of("conv-query-missing", "missing")))
			.containsEntry("exists", false);
	}

	@Test
	void failureSceneReportsCompleteToolPairsUnderStableJsonKey() {
		Map<String, Object> scene = failureSceneFor(List.of(
				new ProjectionMessage("assistant", "", null,
						List.of(new ProjectionToolCall("call-1", "lookup", "{}"))),
				new ProjectionMessage("tool", "{\"ok\":true}", "call-1")));

		assertThat(scene).containsKey("toolPairsComplete")
			.containsEntry("toolPairsComplete", true)
			.doesNotContainKeys("isToolPairsComplete", "hasCompleteToolPairs");
	}

	@Test
	void failureSceneReportsIncompleteToolPairsWhenResponseMissing() {
		Map<String, Object> scene = failureSceneFor(List.of(
				new ProjectionMessage("assistant", "", null,
						List.of(new ProjectionToolCall("call-1", "lookup", "{}")))));

		assertThat(scene).containsEntry("toolPairsComplete", false);
	}

	@Test
	void failureSceneReportsIncompleteToolPairsWhenResponseExtra() {
		Map<String, Object> scene = failureSceneFor(List.of(
				new ProjectionMessage("assistant", "", null,
						List.of(new ProjectionToolCall("call-1", "lookup", "{}"))),
				new ProjectionMessage("tool", "{\"ok\":true}", "call-1"),
				new ProjectionMessage("tool", "{\"ok\":true}", "call-2")));

		assertThat(scene).containsEntry("toolPairsComplete", false);
	}

	@Test
	void failureSceneIgnoresNullIdsWhenCheckingToolPairing() {
		Map<String, Object> scene = failureSceneFor(List.of(
				new ProjectionMessage("assistant", "", null, List.of(
						new ProjectionToolCall("call-1", "lookup", "{}"),
						new ProjectionToolCall(null, "lookup", "{}"))),
				new ProjectionMessage("tool", "{\"ok\":true}", "call-1"),
				new ProjectionMessage("tool", "{\"ok\":true}", null)));

		assertThat(scene).containsEntry("toolPairsComplete", true);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> failureSceneFor(List<ProjectionMessage> messages) {
		ResilientChatService chat = mock(ResilientChatService.class);
		when(chat.buildProjection(eq(CONVERSATION_A), any(AiContext.class), eq(false), isNull()))
			.thenReturn(new ModelProjection("", messages, List.of()));
		RunQueryService describedQuery = new RunQueryService(this.store, this.cancellations,
				this.properties, chat);
		create(RUN_A, CONVERSATION_A);

		Map<String, Object> described = describedQuery.describe(RUN_A);
		return (Map<String, Object>) described.get("failureScene");
	}

}
