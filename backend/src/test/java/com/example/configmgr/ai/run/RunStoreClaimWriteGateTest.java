package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * B3d·c 组合写门：run lease（owner/fence）与会话 claim（ownerToken/fence）同时有效才允许写；
 * claim 丢失、不可确认或被接管时必须只读，且拒写落在快照/帧/台账/事实四条写面上。
 */
class RunStoreClaimWriteGateTest {

	private static final String CONVERSATION = "conv-claim-gate";

	private static final String RUN_ID = TestRunIds.of(CONVERSATION, "gate");

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private LeaseService leases = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(), "inst-c");

	private RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private RequestContextUtils.SafeCloseable scope;

	@BeforeEach
	void setUp() {
		this.scope = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		this.store.create(RUN_ID, CONVERSATION, AiContext.empty(), List.of(), this.codec, null, "test-model",
				new RunSnapshot.FrozenParams(null, null, 4096, false), null, "继续", System.currentTimeMillis());
	}

	@AfterEach
	void tearDown() {
		if (this.scope != null) {
			this.scope.close();
		}
	}

	@Test
	void claimLostRejectsSnapshotFrameLedgerAndFactWrites() {
		LeaseService.Lease runLease = acquireRunLease();
		ClaimToken oldToken = claim("owner-1");
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "snapshot")).isTrue();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "event frame")).isTrue();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "tool execution ledger append")).isTrue();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "fact append")).isTrue();

		takeoverClaim("owner-1", "owner-2");

		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "snapshot")).isFalse();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "event frame")).isFalse();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "tool execution ledger append")).isFalse();
		assertThat(this.store.isWritePermitted(RUN_ID, oldToken, "fact append")).isFalse();

		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.DONE);
		assertThat(this.store.save(snapshot, oldToken)).as("claim 丢失后快照不得落库").isFalse();
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

		PendingToolCall pending = pending();
		this.store.appendLedger(RUN_ID, pending, "result", oldToken);
		assertThat(this.fake.lists).as("claim 丢失后台账不得追加").doesNotContainKey(this.store.ledgerKey(RUN_ID));

		ConversationFactStore facts = new ConversationFactStore(this.fake.redis, this.properties,
				Clock.fixed(Instant.ofEpochMilli(this.fake.nowMs()), ZoneOffset.UTC));
		TurnFact turn = new TurnFact("turn-gate", 0L, 1L, null, Instant.ofEpochMilli(this.fake.nowMs()), "DONE",
				List.of());
		assertThatThrownBy(() -> facts.append(CONVERSATION, turn, oldToken))
			.as("claim 丢失后事实写入必须在 Java/Lua 门处失败").isInstanceOf(RuntimeException.class);

		this.leases.stopDriving(runLease);
	}

	@Test
	void claimUnavailableIsReadOnlyAndCanRetryNextTick() {
		this.leases = spy(this.leases);
		this.store = new RunStore(this.fake.redis, this.properties, this.leases);
		LeaseService.Lease runLease = acquireRunLease();
		ClaimToken token = claim("owner-u");
		String claimKey = ClaimCoordinator.claimKey(CONVERSATION);

		doReturn(LeaseService.LeaseAuthority.UNAVAILABLE).when(this.leases).authority(eq(claimKey), eq("owner-u"));
		assertThat(this.store.isWritePermitted(RUN_ID, token, "snapshot")).as("不可确认必须只读").isFalse();
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.DONE);
		assertThat(this.store.save(snapshot, token)).isFalse();
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.RUNNING);

		doReturn(LeaseService.LeaseAuthority.HELD).when(this.leases).authority(eq(claimKey), eq("owner-u"));
		assertThat(this.store.isWritePermitted(RUN_ID, token, "snapshot")).as("下一拍恢复后可写").isTrue();

		this.leases.stopDriving(runLease);
	}

	@Test
	void staleClaimTokenCannotWriteAfterTakeover() {
		LeaseService.Lease runLease = acquireRunLease();
		ClaimToken oldToken = claim("owner-old");
		ClaimToken newToken = takeoverClaim("owner-old", "owner-new");

		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.DONE);
		assertThat(this.store.save(snapshot, oldToken)).as("旧 claim 不得写").isFalse();
		assertThat(this.store.save(snapshot, newToken)).as("接管者的新 claim 可写").isTrue();
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);

		this.leases.stopDriving(runLease);
	}

	@Test
	void runKeysShareConversationSlot() {
		String tag = RunKeyScope.tag(RUN_ID);
		assertThat(tag).isEqualTo("{c:" + CONVERSATION + "}");
		List<String> keys = List.of(this.store.runKey(RUN_ID), this.store.runStateKey(RUN_ID),
				this.store.pendingKey(RUN_ID), this.store.claimKey(RUN_ID), this.store.ledgerKey(RUN_ID),
				this.store.runLeaseKey(RUN_ID), com.example.configmgr.ai.run.CancellationRegistry.cancelKey(RUN_ID),
				ClaimCoordinator.claimKey(CONVERSATION));
		keys.forEach(key -> assertThat(tagOf(key)).as("键必须使用同一会话槽：%s", key).isEqualTo(tag));
	}

	private LeaseService.Lease acquireRunLease() {
		return this.leases.acquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
				Duration.ofSeconds(60)).lease();
	}

	private ClaimToken claim(String owner) {
		LeaseService.Lease lease = this.leases.acquireFenced(ClaimCoordinator.claimKey(CONVERSATION),
				ClaimCoordinator.claimFenceKey(CONVERSATION), CLAIM_TTL, owner).lease();
		return new ClaimToken(owner, lease.epoch(), Instant.now().plus(CLAIM_TTL));
	}

	private ClaimToken takeoverClaim(String oldOwner, String newOwner) {
		String claimKey = ClaimCoordinator.claimKey(CONVERSATION);
		this.leases.heldLease(claimKey, oldOwner).ifPresent(lease -> {
			this.leases.stopDriving(lease);
			this.leases.release(lease);
		});
		return claim(newOwner);
	}

	private static PendingToolCall pending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-gate");
		pending.setName("start_publish");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		return pending;
	}

	private static String tagOf(String key) {
		int open = key.indexOf('{');
		int close = key.indexOf('}');
		return open >= 0 && close > open ? key.substring(open, close + 1) : key;
	}

}
