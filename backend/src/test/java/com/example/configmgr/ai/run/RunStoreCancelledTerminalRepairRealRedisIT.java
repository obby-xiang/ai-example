package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Redis 上的 CANCELLED 窄修复：验证 repairMode 分支的 Lua 语义（fence → current → outbox、
 * 只写 UI/outbox）与假实现一致。需要 {@code -Dtest.redis.port=<非 6379 的隔离实例>}。
 */
class RunStoreCancelledTerminalRepairRealRedisIT {

	private static final String SESSION_ID = "session-cancelled-repair-real";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "cancelled-repair-real");

	private static final String UI_SNAPSHOT_JSON = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"9\"}";

	private static final String REDIS_HOST = System.getProperty("test.redis.host", "127.0.0.1");

	private static final int REDIS_PORT = Integer.parseInt(System.getProperty("test.redis.port", "6379"));

	private static final int REDIS_DB = Integer.parseInt(System.getProperty("test.redis.db", "14"));

	private final AiProperties properties = new AiProperties();

	private LettuceConnectionFactory factory;

	private StringRedisTemplate redis;

	private RunStore plainStore;

	private LeaseService leasesA;

	private LeaseService leasesB;

	private RunStore storeA;

	private RunStore storeB;

	private LeaseService.Lease heldA;

	private LeaseService.Lease heldB;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
		configuration.setDatabase(REDIS_DB);
		this.factory = new LettuceConnectionFactory(configuration);
		this.factory.afterPropertiesSet();
		this.redis = new StringRedisTemplate(this.factory);
		this.plainStore = new RunStore(this.redis, this.properties);
		this.leasesA = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "repair-inst-a");
		this.leasesB = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "repair-inst-b");
		this.storeA = new RunStore(this.redis, this.properties, this.leasesA);
		this.storeB = new RunStore(this.redis, this.properties, this.leasesB);
		this.storeA.deleteRun(RUN_ID);
	}

	@AfterEach
	void tearDown() {
		if (this.heldA != null) {
			this.leasesA.release(this.heldA);
		}
		if (this.heldB != null) {
			this.leasesB.release(this.heldB);
		}
		this.storeA.deleteRun(RUN_ID);
		this.factory.destroy();
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void repairClaimsMissingCancelledTerminalWithoutTouchingRunOrRunState() {
		this.plainStore.save(cancelledSnapshot());
		String runBefore = this.redis.opsForValue().get(this.plainStore.runKey(RUN_ID));
		String stateBefore = this.redis.opsForValue().get(this.plainStore.runStateKey(RUN_ID));
		TerminalOutbox outbox = cancelledOutbox(0L, 9L, entries("问"));

		RunStore.TerminalRepair repair = this.plainStore.commitCancelledTerminalRepair(cancelledSnapshot(),
				UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());

		assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.CLAIMED);
		assertThat(repair.outbox().payload()).isEqualTo(outbox);
		assertThat(this.redis.opsForValue().get(this.plainStore.runKey(RUN_ID))).as("repair 不得写 ai:run")
			.isEqualTo(runBefore);
		assertThat(this.redis.opsForValue().get(this.plainStore.runStateKey(RUN_ID))).as("repair 不得写 ai:runstate")
			.isEqualTo(stateBefore);
		assertThat(this.redis.hasKey(this.plainStore.fenceKey(RUN_ID))).as("epoch=0 不得写 fence").isFalse();
		assertThat(this.redis.opsForValue().get(this.plainStore.uiSnapshotKey(RUN_ID))).isEqualTo(UI_SNAPSHOT_JSON);
		assertThat(this.redis.opsForValue().get(this.plainStore.uiSnapshotVersionKey(RUN_ID))).isEqualTo("9");
		assertThat(this.redis.opsForHash().entries(this.plainStore.terminalOutboxKey(RUN_ID)))
			.containsEntry("state", TerminalOutbox.PENDING)
			.containsEntry("payload", outbox.toJson())
			.containsEntry("runEpoch", "0");
	}

	@Test
	void repairRefusesMatchingOutboxWhenTheRunIsAlreadyDone() {
		this.plainStore.save(snapshot(RunSnapshot.DONE));
		String runBefore = this.redis.opsForValue().get(this.plainStore.runKey(RUN_ID));
		TerminalOutbox outbox = cancelledOutbox(0L, 9L, entries("问"));
		seedOutbox(outbox);

		RunStore.TerminalRepair repair = this.plainStore.commitCancelledTerminalRepair(cancelledSnapshot(),
				UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());

		assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.STATE_MISMATCH);
		assertThat(repair.outbox()).isNull();
		assertThat(this.redis.opsForValue().get(this.plainStore.runKey(RUN_ID))).isEqualTo(runBefore);
		assertThat(this.redis.opsForValue().get(this.plainStore.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.DONE);
		assertThat(this.redis.opsForHash().entries(this.plainStore.terminalOutboxKey(RUN_ID)))
			.containsEntry("payload", outbox.toJson());
		assertThat(this.redis.hasKey(this.plainStore.uiSnapshotKey(RUN_ID))).isFalse();
	}

	@Test
	void repairRefusesStaleFenceEvenWithMatchingOutbox() {
		// 先落 CANCELLED 事实再持租：持租后 save(CANCELLED) 会随终态释放租约，A 就没有可比对的 epoch 了。
		this.plainStore.save(cancelledSnapshot());
		this.heldA = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		long epochA = this.storeA.heldRunEpoch(RUN_ID);
		TerminalOutbox outbox = cancelledOutbox(epochA, 9L, entries("问"));
		seedOutbox(outbox);
		this.redis.delete(this.storeA.runLeaseKey(RUN_ID));
		this.heldB = this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		long fence = Long.parseLong(this.redis.opsForValue().get(this.storeA.fenceKey(RUN_ID)));
		assertThat(fence).isGreaterThan(epochA);

		RunStore.TerminalRepair repair = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
				UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());

		assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.STALE_EPOCH);
		assertThat(repair.outbox()).isNull();
		assertThat(this.redis.opsForHash().entries(this.storeA.terminalOutboxKey(RUN_ID)))
			.containsEntry("payload", outbox.toJson());
		assertThat(this.redis.hasKey(this.storeA.uiSnapshotVersionKey(RUN_ID))).isFalse();
	}

	@Test
	void repeatedRepairResumesFromTheStoredOutboxPayload() {
		this.plainStore.save(cancelledSnapshot());
		TerminalOutbox first = cancelledOutbox(0L, 9L, entries("问"));
		TerminalOutbox replay = cancelledOutbox(0L, 11L, entries("重放的问"));

		assertThat(this.plainStore.commitCancelledTerminalRepair(cancelledSnapshot(), UI_SNAPSHOT_JSON,
				first.snapshotVersion(), first.toJson()).result())
			.isEqualTo(RunStore.TerminalRepairResult.CLAIMED);
		RunStore.TerminalRepair resumed = this.plainStore.commitCancelledTerminalRepair(cancelledSnapshot(),
				"{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"11\"}", replay.snapshotVersion(), replay.toJson());

		assertThat(resumed.result()).isEqualTo(RunStore.TerminalRepairResult.RESUMED);
		assertThat(resumed.outbox().payload().toJson()).isEqualTo(first.toJson());
		assertThat(this.redis.opsForValue().get(this.plainStore.uiSnapshotVersionKey(RUN_ID))).isEqualTo("9");
		assertThat(this.redis.opsForValue().get(this.plainStore.uiSnapshotKey(RUN_ID))).isEqualTo(UI_SNAPSHOT_JSON);
	}

	private void seedOutbox(TerminalOutbox outbox) {
		this.redis.opsForHash().putAll(this.plainStore.terminalOutboxKey(RUN_ID), Map.of(
				"payload", outbox.toJson(), "state", TerminalOutbox.PENDING,
				"runEpoch", String.valueOf(outbox.runEpoch())));
	}

	private RunSnapshot snapshot(String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(1L);
		snapshot.setStatus(status);
		snapshot.setCancelled(RunSnapshot.CANCELLED.equals(status));
		return snapshot;
	}

	private RunSnapshot cancelledSnapshot() {
		return snapshot(RunSnapshot.CANCELLED);
	}

	private TerminalOutbox cancelledOutbox(long epoch, long snapshotVersion, List<TranscriptEntry> entries) {
		return new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, epoch, RunSnapshot.CANCELLED, snapshotVersion,
				entries, false, 3L);
	}

	private List<TranscriptEntry> entries(String text) {
		return List.of(TranscriptEntries.user(RUN_ID, 1L, 2L, text));
	}

}
