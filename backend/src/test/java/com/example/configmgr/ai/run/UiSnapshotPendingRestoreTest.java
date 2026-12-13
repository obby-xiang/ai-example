package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 自动前端工具认领的<b>同槽原子事实</b>：pending 认领字段（claimant/instance）、UI 快照 pending 与
 * {@code snapshotVersion} 一次推进；{@code coveredSeq} 不变；同令牌双页签只有一个 WON；
 * 已结算条目不再授权；认领后崩溃不自动解认领但可被用户取消收敛；重复 reissue 换发令牌后旧令牌失效。
 */
class UiSnapshotPendingRestoreTest {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final String REDIS_HOST = System.getProperty("test.redis.host", "127.0.0.1");
	private static final int REDIS_PORT = Integer.parseInt(System.getProperty("test.redis.port", "6379"));
	private static final int REDIS_DB = Integer.parseInt(System.getProperty("test.redis.db", "14"));

	private static final long RUN_EPOCH = 5L;
	private static final long COVERED_SEQ = 10L;
	private static final long INITIAL_VERSION = 3L;
	private static final String TOOL_CALL_ID = "call-claim-1";
	private static final String INITIAL_TOKEN = "token-initial";
	private static final String CLAIMANT_A = "tab-a";
	private static final String CLAIMANT_B = "tab-b";

	private LettuceConnectionFactory factory;
	private StringRedisTemplate redis;
	private RunStore store;
	private String runId;
	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
		configuration.setDatabase(REDIS_DB);
		this.factory = new LettuceConnectionFactory(configuration);
		this.factory.afterPropertiesSet();
		this.redis = new StringRedisTemplate(this.factory);
		this.redis.afterPropertiesSet();
		this.store = new RunStore(this.redis, new AiProperties());
		this.runId = TestRunIds.of("conv-ui-restore", "claim-" + UUID.randomUUID());
		seedSuspendedRun(INITIAL_TOKEN);
	}

	@AfterEach
	void tearDown() {
		if (this.redis != null) {
			RedisFrameStore frames = new RedisFrameStore(this.redis, new AiProperties());
			this.redis.delete(List.of(this.store.runKey(this.runId), this.store.pendingKey(this.runId),
					this.store.claimKey(this.runId), this.store.uiSnapshotKey(this.runId),
					this.store.uiSnapshotVersionKey(this.runId), this.store.reqKey(this.runId),
					this.store.fenceKey(this.runId), this.store.decidedKey(this.runId),
					CancellationRegistry.cancelKey(this.runId), frames.seqKey(this.runId),
					frames.streamKey(this.runId), frames.trimKey(this.runId),
					RunStore.runScopedKey(RedisFrameStore.ACK_PREFIX, this.runId)));
		}
		if (this.factory != null) {
			this.factory.destroy();
		}
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void claimWritesPendingAndSnapshotVersionInSameSlot() throws Exception {
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(claim.outcome()).as("claim outcome").isEqualTo("WON");
		assertThat(claim.snapshotVersion()).isEqualTo(INITIAL_VERSION + 1);

		ObjectNode pending = pendingOf();
		assertThat(pending.path("claimedEpoch").asLong()).isEqualTo(RUN_EPOCH);
		assertThat(pending.path("claimedAtMs").asLong()).isPositive();
		assertThat(pending.path("claimantId").asText()).isEqualTo(CLAIMANT_A);
		assertThat(pending.path("executedBy").asText()).isEqualTo(this.store.instanceId());
		assertThat(pending.path("executed").asBoolean()).isFalse();

		ObjectNode snapshot = snapshotOf();
		assertThat(snapshot.path("snapshotVersion").asLong()).isEqualTo(INITIAL_VERSION + 1);
		assertThat(snapshot.path("coveredSeq").asLong()).isEqualTo(COVERED_SEQ);
		ObjectNode snapshotPending = (ObjectNode) snapshot.path("pending").get(0);
		assertThat(snapshotPending.path("claimedEpoch").asLong()).isEqualTo(RUN_EPOCH);
		assertThat(snapshotPending.path("claimantId").asText()).isEqualTo(CLAIMANT_A);
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(INITIAL_VERSION + 1);
	}

	@Test
	void secondTabLosesAndOnlyOneWonExists() {
		RunStore.FrontendClaim first = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		RunStore.FrontendClaim second = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_B, "token-other-tab");

		assertThat(first.isWon()).isTrue();
		assertThat(second.isWon()).isFalse();
		assertThat(second.outcome()).isEqualTo("LOST");
	}

	@Test
	void sameTokenDifferentClaimantOnlyFirstWins() {
		RunStore.FrontendClaim first = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		RunStore.FrontendClaim sameToken = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_B, INITIAL_TOKEN);

		assertThat(first.isWon()).isTrue();
		assertThat(sameToken.outcome()).isEqualTo("LOST");
		assertThat(sameToken.isWon()).isFalse();
	}

	@Test
	void claimAfterSettledEntryIsNotAuthorized() throws Exception {
		ObjectNode settled = pendingOf();
		settled.put("status", PendingToolCall.FRONTEND_RESULT);
		settled.put("resultText", "{\"page\":\"tasks\"}");
		this.redis.opsForHash().put(this.store.pendingKey(this.runId), TOOL_CALL_ID, settled.toString());
		this.redis.opsForHash().put(this.store.claimKey(this.runId), TOOL_CALL_ID,
				RUN_EPOCH + "|" + CLAIMANT_A + "|" + INITIAL_TOKEN);

		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(claim.outcome()).isEqualTo("LOST");
		assertThat(claim.isWon()).isFalse();
	}

	@Test
	void sameTokenReclaimAfterCrashStaysWonWithoutNewVersion() {
		RunStore.FrontendClaim first = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		RunStore.FrontendClaim retry = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(first.isWon()).isTrue();
		assertThat(retry.isWon()).isTrue();
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(first.snapshotVersion());
	}

	@Test
	void staleEpochClaimIsRefusedWithoutWriting() throws Exception {
		RunStore.FrontendClaim stale = this.store.claimFrontendExecution(this.runId, RUN_EPOCH - 1, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(stale.outcome()).isEqualTo("STALE");
		assertThat(pendingOf().path("claimedAtMs").asLong()).isZero();
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(INITIAL_VERSION);
	}

	@Test
	void cancelledRunClaimIsRefused() {
		this.redis.opsForValue().set(CancellationRegistry.cancelKey(this.runId), "1");

		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(claim.outcome()).isEqualTo("CANCELLED");
		assertThat(claim.isWon()).isFalse();
	}

	@Test
	void reissueTokenRotationInvalidatesPreviousToken() throws Exception {
		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-reissued", INITIAL_VERSION);

		assertThat(mint.minted()).isTrue();
		assertThat(mint.snapshotVersion()).isEqualTo(INITIAL_VERSION + 1);
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo("token-reissued");

		RunStore.FrontendClaim staleToken = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		RunStore.FrontendClaim current = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, "token-reissued");

		assertThat(staleToken.outcome()).isEqualTo("STALE");
		assertThat(current.isWon()).isTrue();
	}

	@Test
	void repeatedReissueOnSameSnapshotVersionHasSingleWinner() {
		RunStore.FrontendTokenMint first = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				"token-a", INITIAL_VERSION);
		RunStore.FrontendTokenMint second = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				"token-b", INITIAL_VERSION);

		assertThat(first.minted()).isTrue();
		assertThat(second.minted()).isFalse();
		assertThat(second.outcome()).isEqualTo("STALE");
	}

	@Test
	void mintAfterCancelIsRefusedWithoutTokenChange() throws Exception {
		this.redis.opsForValue().set(CancellationRegistry.cancelKey(this.runId), "1");

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-after-cancel", INITIAL_VERSION);

		assertThat(mint.minted()).isFalse();
		assertThat(mint.outcome()).isEqualTo("CANCELLED");
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(INITIAL_VERSION);
	}

	@Test
	void mintIsRefusedWhenFenceOrRunEpochIsStale() throws Exception {
		this.redis.opsForValue().set(this.store.fenceKey(this.runId), String.valueOf(RUN_EPOCH + 1));
		RunStore.FrontendTokenMint fenced = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-fenced", INITIAL_VERSION);
		this.redis.delete(this.store.fenceKey(this.runId));
		RunStore.FrontendTokenMint staleEpoch = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH - 1,
				TOOL_CALL_ID, "token-stale-epoch", INITIAL_VERSION);

		assertThat(fenced.outcome()).isEqualTo("STALE");
		assertThat(staleEpoch.outcome()).isEqualTo("STALE");
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);
	}

	@Test
	void mintInitializesMissingVersionFromSnapshotInsteadOfRestartingAtOne() throws Exception {
		this.redis.delete(this.store.uiSnapshotVersionKey(this.runId));

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-init", INITIAL_VERSION);

		assertThat(mint.minted()).isTrue();
		assertThat(mint.snapshotVersion()).isEqualTo(INITIAL_VERSION + 1);
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(INITIAL_VERSION + 1);
		assertThat(snapshotOf().path("snapshotVersion").asLong()).isEqualTo(INITIAL_VERSION + 1);
	}

	@Test
	void mintWithoutSnapshotOrVersionFailsClosedForExpectedVersion() throws Exception {
		this.redis.delete(List.of(this.store.uiSnapshotKey(this.runId),
				this.store.uiSnapshotVersionKey(this.runId)));

		RunStore.FrontendTokenMint stale = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-fresh", INITIAL_VERSION);

		assertThat(stale.minted()).isFalse();
		assertThat(stale.outcome()).isEqualTo("STALE");
		assertThat(this.redis.opsForValue().get(this.store.uiSnapshotVersionKey(this.runId))).isNull();
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);

		RunStore.FrontendTokenMint fresh = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-fresh", 0L);

		assertThat(fresh.minted()).isTrue();
		assertThat(fresh.snapshotVersion()).isEqualTo(1L);
	}

	@Test
	void cancelConvergesClaimedFrontendWithoutResult() {
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		assertThat(claim.isWon()).isTrue();
		PendingToolCall claimed = this.store.pendingLenient(this.runId, TOOL_CALL_ID);
		claimed.setStatus(PendingToolCall.CANCELLED);
		claimed.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.CANCELLED.wire());

		boolean cancelled = this.store.cancelPending(this.runId, claimed);

		assertThat(cancelled).isTrue();
		assertThat(this.store.pendingLenient(this.runId, TOOL_CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.CANCELLED);
		assertThat(this.redis.opsForHash().hasKey(this.store.claimKey(this.runId), TOOL_CALL_ID)).isTrue();
	}

	@Test
	void mintReportsClaimedEntryAsConflictInsteadOfStateUnavailable() throws Exception {
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);
		assertThat(claim.isWon()).isTrue();
		long claimedVersion = this.store.readUiSnapshotVersion(this.runId);

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-after-claim", claimedVersion);

		assertThat(mint.minted()).isFalse();
		assertThat(mint.outcome()).isEqualTo("CONFLICT_CLAIMED");
		assertThat(mint.snapshotVersion()).isEqualTo(claimedVersion);
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(claimedVersion);
	}

	@Test
	void mintKeepsEmptyArraysAndSnapshotStillHydrates() throws Exception {
		seedEmptyArraysSnapshot(INITIAL_VERSION);

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-empty", INITIAL_VERSION);

		assertThat(mint.minted()).isTrue();
		ObjectNode snapshot = snapshotOf();
		assertThat(snapshot.path("parts").isArray()).isTrue();
		assertThat(snapshot.path("parts")).isEmpty();
		assertThat(snapshot.path("pending").isArray()).isTrue();
		assertThat(snapshot.path("pending")).isEmpty();
		UiRunSnapshot hydrated = MAPPER.readValue(snapshot.toString(), UiRunSnapshot.class);
		assertThat(hydrated.parts()).isEmpty();
		assertThat(hydrated.pending()).isEmpty();
		assertThat(hydrated.snapshotVersion()).isEqualTo(mint.snapshotVersion());
	}

	@Test
	void claimKeepsEmptyArraysAndNestedEmptyArrays() throws Exception {
		seedEmptyPartsSnapshotWithPreflight(INITIAL_VERSION);

		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, TOOL_CALL_ID,
				CLAIMANT_A, INITIAL_TOKEN);

		assertThat(claim.isWon()).isTrue();
		ObjectNode snapshot = snapshotOf();
		assertThat(snapshot.path("parts").isArray()).isTrue();
		assertThat(snapshot.path("parts")).isEmpty();
		ObjectNode projectedPending = (ObjectNode) snapshot.path("pending").get(0);
		assertThat(snapshot.path("pending").isArray()).isTrue();
		assertThat(projectedPending.path("claimantId").asText()).isEqualTo(CLAIMANT_A);
		assertThat(projectedPending.path("preflight").path("checks").isArray()).isTrue();
		assertThat(projectedPending.path("preflight").path("checks")).isEmpty();
		assertThat(projectedPending.path("preflight").path("impact").isObject()).isTrue();
		assertThat(projectedPending.path("preflight").path("impact")).isEmpty();
		UiRunSnapshot hydrated = MAPPER.readValue(snapshot.toString(), UiRunSnapshot.class);
		assertThat(hydrated.parts()).isEmpty();
		assertThat(hydrated.pending()).hasSize(1);
	}

	@Test
	void mintIsRefusedWhenRunIsNotSuspended() throws Exception {
		ObjectNode run = (ObjectNode) MAPPER.readTree(this.redis.opsForValue().get(this.store.runKey(this.runId)));
		run.put("status", RunSnapshot.RUNNING);
		this.redis.opsForValue().set(this.store.runKey(this.runId), run.toString());

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-running", INITIAL_VERSION);

		assertThat(mint.minted()).isFalse();
		assertThat(mint.outcome()).isEqualTo("CONFLICT_STATUS");
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);
	}

	@Test
	void mintIsStateUnavailableWhenRunKeyIsMissing() throws Exception {
		this.redis.delete(this.store.runKey(this.runId));

		RunStore.FrontendTokenMint mint = this.store.mintFrontendExecutionToken(this.runId, RUN_EPOCH,
				TOOL_CALL_ID, "token-no-run", INITIAL_VERSION);

		assertThat(mint.minted()).isFalse();
		assertThat(mint.outcome()).isEqualTo("STATE_UNAVAILABLE");
		assertThat(pendingOf().path("executionToken").asText()).isEqualTo(INITIAL_TOKEN);
		assertThat(this.store.readUiSnapshotVersion(this.runId)).isEqualTo(INITIAL_VERSION);
	}

	@Test
	void reissueTwoCandidatesArchivesBothFramesBeyondCoveredSeq() {
		seedSecondPending("call-claim-2");
		RedisFrameStore frames = new RedisFrameStore(this.redis, new AiProperties());
		frames.appendAndAllocateSeq(this.runId, frameOf(), null, 0L);
		frames.appendAndAllocateSeq(this.runId, frameOf(), null, 0L);
		rewriteSnapshotCoveredSeq(2L);
		SseChatEmitter emitter = new SseChatEmitter(this.runId, this.store, frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), new NoopWakeBus(),
				null, null);
		ConfirmGate gate = gateWith(emitter);

		ConfirmGate.FrontendReissue result = gate.reissueFrontendRequests(this.runId, RUN_EPOCH, INITIAL_VERSION);

		assertThat(result.outcome()).isEqualTo("REISSUED");
		assertThat(result.reissued()).hasSize(2);
		List<Map<String, Object>> archived = frames.readFrom(this.runId, 2L, 0);
		assertThat(archived).filteredOn(frame -> "frontend_tool_request".equals(frame.get("type"))).hasSize(2);
		assertThat(archived).allSatisfy(frame -> assertThat(Long.parseLong(String.valueOf(frame.get("seq"))))
			.isGreaterThan(2L));
		assertThat(result.snapshotVersion()).isEqualTo(this.store.readUiSnapshotVersion(this.runId));
	}

	@Test
	void reissueCountsOnlyArchivedFramesAsReissued() {
		seedSecondPending("call-claim-2");
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.frontendToolRequest(any(), any())).thenReturn(true, false);
		ConfirmGate gate = gateWith(emitter);

		ConfirmGate.FrontendReissue result = gate.reissueFrontendRequests(this.runId, RUN_EPOCH, INITIAL_VERSION);

		assertThat(result.accepted()).isTrue();
		assertThat(result.outcome()).isEqualTo("PARTIAL");
		assertThat(result.reissued()).hasSize(1);
		assertThat(result.skipped()).anySatisfy(entry -> assertThat(entry).containsEntry("outcome",
				"FRAME_NOT_ARCHIVED"));
	}

	@Test
	void staleProjectionDoesNotClearClaim() {
		UiRunProjector projector = new UiRunProjector(this.runId);
		projector.hydrate(snapshotWithClaim(CLAIMANT_A));
		PendingToolCall stale = new PendingToolCall();
		stale.setToolCallId(TOOL_CALL_ID);
		stale.setName("navigate_to");
		stale.setKind(PendingToolCall.KIND_FRONTEND);
		stale.setStatus(PendingToolCall.PENDING);

		projector.recordPending(stale);
		UiRunSnapshot.Pending projected = projector.snapshot(RUN_EPOCH, 1L, 101L).pending().getFirst();

		assertThat(projected.claimantId()).isEqualTo(CLAIMANT_A);
		assertThat(projected.claimedAtMs()).isEqualTo(1000L);
		assertThat(projected.executedBy()).isEqualTo("test-instance");
	}

	@Test
	void reissuedRequestFrameSeqExceedsCoveredSeq() {
		InMemoryFrameStore frames = new InMemoryFrameStore();
		Map<String, Object> last = new LinkedHashMap<>();
		last.put("type", "delta");
		last.put("seq", 5L);
		frames.seed(this.runId, last);
		RunStore mocked = mock(RunStore.class);
		when(mocked.readUiSnapshot(this.runId)).thenReturn(snapshotJson(5L, 5L));
		when(mocked.readUiSnapshotVersion(this.runId)).thenReturn(5L);
		SseChatEmitter emitter = new SseChatEmitter(this.runId, mocked, frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), new NoopWakeBus(),
				null, null);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(TOOL_CALL_ID);
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setExecutionToken("token-reissued");

		emitter.frontendToolRequest(pending, 120);

		List<Map<String, Object>> archived = frames.readFrom(this.runId, 0L, 0);
		Map<String, Object> reissued = archived.getLast();
		assertThat(reissued).containsEntry("type", "frontend_tool_request");
		assertThat(((Number) reissued.get("seq")).longValue()).isGreaterThan(5L);
		assertThat(reissued).containsEntry("executionToken", "token-reissued");
	}

	private void seedEmptyArraysSnapshot(long version) {
		ObjectNode snapshot = baseSnapshot(version);
		snapshot.putArray("parts");
		snapshot.putArray("pending");
		this.redis.opsForValue().set(this.store.uiSnapshotKey(this.runId), snapshot.toString());
		this.redis.opsForValue().set(this.store.uiSnapshotVersionKey(this.runId), String.valueOf(version));
	}

	private void seedEmptyPartsSnapshotWithPreflight(long version) {
		ObjectNode snapshot = baseSnapshot(version);
		snapshot.putArray("parts");
		ObjectNode pendingItem = snapshot.putArray("pending").addObject();
		pendingItem.put("batchIndex", 0);
		pendingItem.put("toolCallId", TOOL_CALL_ID);
		pendingItem.put("name", "navigate_to");
		pendingItem.put("kind", PendingToolCall.KIND_FRONTEND);
		pendingItem.put("status", PendingToolCall.PENDING);
		pendingItem.put("claimedAtMs", "0");
		pendingItem.put("claimedEpoch", "0");
		pendingItem.putNull("executedBy");
		ObjectNode preflight = pendingItem.putObject("preflight");
		preflight.putArray("checks");
		preflight.putObject("impact");
		this.redis.opsForValue().set(this.store.uiSnapshotKey(this.runId), snapshot.toString());
		this.redis.opsForValue().set(this.store.uiSnapshotVersionKey(this.runId), String.valueOf(version));
	}

	private ObjectNode baseSnapshot(long version) {
		ObjectNode snapshot = MAPPER.createObjectNode();
		snapshot.put("runId", this.runId);
		snapshot.put("sessionId", "session-claim");
		snapshot.put("tenantId", 1L);
		snapshot.put("userId", 101L);
		snapshot.put("runEpoch", String.valueOf(RUN_EPOCH));
		snapshot.put("snapshotVersion", String.valueOf(version));
		snapshot.put("coveredSeq", String.valueOf(COVERED_SEQ));
		snapshot.put("status", RunSnapshot.SUSPENDED);
		return snapshot;
	}

	private ConfirmGate gateWith(SseChatEmitter emitter) {
		RunRegistry registry = mock(RunRegistry.class);
		when(registry.of(this.runId)).thenReturn(emitter);
		return new ConfirmGate(this.store, registry, new AiProperties(), mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), List.of());
	}

	private void seedSecondPending(String toolCallId) {
		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", toolCallId);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"export\"}");
		pending.put("hitl", false);
		pending.put("req", true);
		pending.put("requestedAtMs", "1");
		pending.put("claimedAtMs", "0");
		pending.put("claimedEpoch", "0");
		pending.put("executed", false);
		this.redis.opsForHash().put(this.store.pendingKey(this.runId), toolCallId, pending.toString());
	}

	private static Map<String, Object> frameOf() {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", "delta");
		frame.put("atMs", 1L);
		frame.put("text", "seed");
		return frame;
	}

	private void rewriteSnapshotCoveredSeq(long coveredSeq) {
		try {
			ObjectNode snapshot = snapshotOf();
			snapshot.put("coveredSeq", String.valueOf(coveredSeq));
			this.redis.opsForValue().set(this.store.uiSnapshotKey(this.runId), snapshot.toString());
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private void seedSuspendedRun(String token) {
		ObjectNode run = MAPPER.createObjectNode();
		run.put("runId", this.runId);
		run.put("sessionId", "session-claim");
		run.put("tenantId", 1L);
		run.put("userId", 101L);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("runEpoch", String.valueOf(RUN_EPOCH));
		this.redis.opsForValue().set(this.store.runKey(this.runId), run.toString());

		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", TOOL_CALL_ID);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"tasks\"}");
		pending.put("hitl", false);
		pending.put("req", true);
		pending.put("executionToken", token);
		pending.put("claimedAtMs", "0");
		pending.put("claimedEpoch", "0");
		pending.put("executed", false);
		this.redis.opsForHash().put(this.store.pendingKey(this.runId), TOOL_CALL_ID, pending.toString());

		ObjectNode snapshot = MAPPER.createObjectNode();
		snapshot.put("runId", this.runId);
		snapshot.put("snapshotVersion", String.valueOf(INITIAL_VERSION));
		snapshot.put("coveredSeq", String.valueOf(COVERED_SEQ));
		snapshot.put("status", RunSnapshot.SUSPENDED);
		// 必须是非空数组：Redis Lua 的 cjson 会把空 table 编码成 {}，下一帧 hydrate 就读不回来了。
		ObjectNode part = snapshot.putArray("parts").addObject();
		part.put("kind", "text");
		part.put("text", "已挂起");
		part.put("seq", "1");
		ObjectNode snapshotPending = snapshot.putArray("pending").addObject();
		snapshotPending.put("batchIndex", 0);
		snapshotPending.put("toolCallId", TOOL_CALL_ID);
		snapshotPending.put("name", "navigate_to");
		snapshotPending.put("kind", PendingToolCall.KIND_FRONTEND);
		snapshotPending.put("status", PendingToolCall.PENDING);
		snapshotPending.put("claimedAtMs", "0");
		snapshotPending.put("claimedEpoch", "0");
		snapshotPending.putNull("executedBy");
		this.redis.opsForValue().set(this.store.uiSnapshotKey(this.runId), snapshot.toString());
		this.redis.opsForValue().set(this.store.uiSnapshotVersionKey(this.runId),
				String.valueOf(INITIAL_VERSION));
	}

	private ObjectNode pendingOf() throws Exception {
		Object raw = this.redis.opsForHash().get(this.store.pendingKey(this.runId), TOOL_CALL_ID);
		assertThat(raw).isNotNull();
		return (ObjectNode) MAPPER.readTree(String.valueOf(raw));
	}

	private ObjectNode snapshotOf() throws Exception {
		String raw = this.redis.opsForValue().get(this.store.uiSnapshotKey(this.runId));
		assertThat(raw).isNotNull();
		return (ObjectNode) MAPPER.readTree(raw);
	}

	private UiRunSnapshot snapshotWithClaim(String claimant) {
		UiRunSnapshot.Pending pending = new UiRunSnapshot.Pending(0, TOOL_CALL_ID, "navigate_to",
				PendingToolCall.KIND_FRONTEND, "{\"page\":\"tasks\"}", PendingToolCall.PENDING, true, null, null, null,
				null, null, null, null, false, "test-instance", 1000L, RUN_EPOCH, null, false, false, claimant);
		return new UiRunSnapshot(this.runId, "session-claim", 1L, 101L, RUN_EPOCH, 4L, COVERED_SEQ,
				RunSnapshot.SUSPENDED, List.of(), List.of(pending), null, 1000L);
	}

	private String snapshotJson(long coveredSeq, long version) {
		UiRunSnapshot snapshot = new UiRunSnapshot(this.runId, "session-claim", 1L, 101L, RUN_EPOCH, version,
				coveredSeq, RunSnapshot.SUSPENDED, List.of(), List.of(), null, 1000L);
		try {
			return MAPPER.writeValueAsString(snapshot);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}
}
