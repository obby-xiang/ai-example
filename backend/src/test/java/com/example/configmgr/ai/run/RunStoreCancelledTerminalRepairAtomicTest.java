package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CANCELLED 同终态缺 done 的窄修复原子面：{@code repairMode} 与普通终态提交共用同一条 run 槽 Lua，
 * 判据顺序仍是 <b>fence → current → outbox</b>；只写 UI 投影与 outbox，不写
 * {@code ai:run}/{@code ai:runstate}/lease/fence。
 */
class RunStoreCancelledTerminalRepairAtomicTest {

	private static final String SESSION_ID = "session-cancelled-repair";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "cancelled-repair");

	private static final String UI_SNAPSHOT_JSON = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"9\"}";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final LeaseService leaseA = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-a");

	private final LeaseService leaseB = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-b");

	private final RunStore storeA = new RunStore(this.fake.redis, this.properties, this.leaseA);

	private final RunStore storeB = new RunStore(this.fake.redis, this.properties, this.leaseB);

	@Test
	void repairClaimsMissingCancelledTerminalWithoutTouchingRunOrFence() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			long epoch = holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.CANCELLED);
			String runBefore = this.fake.string(this.storeA.runKey(RUN_ID));
			String stateBefore = this.fake.string(this.storeA.runStateKey(RUN_ID));
			String fenceBefore = this.fake.string(this.storeA.fenceKey(RUN_ID));
			TerminalOutbox outbox = cancelledOutbox(epoch);

			RunStore.TerminalRepair repair = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
					UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());

			assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.CLAIMED);
			assertThat(repair.outbox()).isNotNull();
			assertThat(repair.outbox().payload()).isEqualTo(outbox);
			assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).as("repair 不得写 ai:run").isEqualTo(runBefore);
			assertThat(this.fake.string(this.storeA.runStateKey(RUN_ID))).as("repair 不得写 ai:runstate")
				.isEqualTo(stateBefore);
			assertThat(this.fake.string(this.storeA.fenceKey(RUN_ID))).as("repair 不得推进 fence")
				.isEqualTo(fenceBefore);
			assertThat(this.fake.string(this.storeA.uiSnapshotKey(RUN_ID))).isEqualTo(UI_SNAPSHOT_JSON);
			assertThat(this.fake.string(this.storeA.uiSnapshotVersionKey(RUN_ID))).isEqualTo("9");
			assertThat(this.fake.hashTables.get(this.storeA.terminalOutboxKey(RUN_ID)))
				.containsEntry("state", TerminalOutbox.PENDING)
				.containsEntry("payload", outbox.toJson())
				.containsEntry("runEpoch", String.valueOf(epoch));
		}
	}

	@Test
	void repairRefusesMatchingOutboxWhenTheRunIsAlreadyDone() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.DONE);
			TerminalOutbox outbox = cancelledOutbox(this.storeA.heldRunEpoch(RUN_ID));
			seedOutbox(outbox);
			assertNoBusinessWrite(() -> {
				RunStore.TerminalRepair repair = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
						UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());
				assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.STATE_MISMATCH);
				assertThat(repair.outbox()).isNull();
			});
		}
	}

	@Test
	void repairRefusesStaleFenceEvenWithMatchingOutbox() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			long epochA = holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.CANCELLED);
			TerminalOutbox outbox = cancelledOutbox(epochA);
			seedOutbox(outbox);
			// 换主：A 的租约键被摘除，B 接管并把 fence 推进到更大 epoch；A 的进程内视图仍是 HELD。
			this.fake.dropKey(this.storeA.runLeaseKey(RUN_ID));
			holdLease(this.leaseB, this.storeB);
			assertThat(this.storeA.fenceEpoch(RUN_ID)).isGreaterThan(epochA);
			assertNoBusinessWrite(() -> {
				RunStore.TerminalRepair repair = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
						UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());
				assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.STALE_EPOCH);
				assertThat(repair.outbox()).isNull();
			});
		}
	}

	@Test
	void repairRefusesForeignOutboxWithoutWritingAnything() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.CANCELLED);
			TerminalOutbox foreign = new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L,
					this.storeA.heldRunEpoch(RUN_ID), RunSnapshot.DONE, 9L, entries(), false, 3L);
			seedOutbox(foreign);
			assertNoBusinessWrite(() -> {
				RunStore.TerminalRepair repair = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
						UI_SNAPSHOT_JSON, 9L, cancelledOutbox(this.storeA.heldRunEpoch(RUN_ID)).toJson());
				assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.OUTBOX_CONFLICT);
				assertThat(repair.outbox()).isNull();
			});
		}
	}

	@Test
	void repeatedRepairResumesFromTheStoredOutboxPayload() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			long epoch = holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.CANCELLED);
			TerminalOutbox first = cancelledOutbox(epoch);
			TerminalOutbox replay = new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, epoch, RunSnapshot.CANCELLED,
					11L, entries(), true, 4L);

			assertThat(this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(), UI_SNAPSHOT_JSON,
					first.snapshotVersion(), first.toJson()).result())
				.isEqualTo(RunStore.TerminalRepairResult.CLAIMED);
			RunStore.TerminalRepair resumed = this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
					"{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"11\"}", replay.snapshotVersion(), replay.toJson());

			assertThat(resumed.result()).isEqualTo(RunStore.TerminalRepairResult.RESUMED);
			assertThat(resumed.outbox().payload().toJson()).as("RESUMED 必须以存储 payload 为准，而不是本次入参")
				.isEqualTo(first.toJson());
			assertThat(this.fake.string(this.storeA.uiSnapshotVersionKey(RUN_ID))).as("RESUMED 零写")
				.isEqualTo("9");
			assertThat(this.fake.string(this.storeA.uiSnapshotKey(RUN_ID))).isEqualTo(UI_SNAPSHOT_JSON);
		}
	}

	@Test
	void concurrentRepairYieldsExactlyOneClaimAndOneResume() throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			long epoch = holdLease(this.leaseA, this.storeA);
			seedRun(RunSnapshot.CANCELLED);
			TerminalOutbox outbox = cancelledOutbox(epoch);
			CountDownLatch start = new CountDownLatch(1);
			List<RunStore.TerminalRepairResult> results = new CopyOnWriteArrayList<>();
			ExecutorService pool = Executors.newFixedThreadPool(2);
			try {
				for (int i = 0; i < 2; i++) {
					pool.execute(() -> {
						try (RequestContextUtils.SafeCloseable identity = RequestContextUtils.useContext(1L, 101L)) {
							start.await(5, TimeUnit.SECONDS);
							results.add(this.storeA.commitCancelledTerminalRepair(cancelledSnapshot(),
									UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson()).result());
						}
						catch (InterruptedException ex) {
							Thread.currentThread().interrupt();
						}
					});
				}
				start.countDown();
				pool.shutdown();
				assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
			}
			finally {
				pool.shutdownNow();
			}

			assertThat(results).containsExactlyInAnyOrder(RunStore.TerminalRepairResult.CLAIMED,
					RunStore.TerminalRepairResult.RESUMED);
			assertThat(this.fake.hashTables.get(this.storeA.terminalOutboxKey(RUN_ID)).get("payload"))
				.isEqualTo(outbox.toJson());
		}
	}

	@Test
	void lostLeaseInstanceCannotRepair() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			// B 曾持租，随后 A 接管：B 的 verifyHeld 钉住 LOST 墓碑 ⇒ 写权限只读。
			long epochB = holdLease(this.leaseB, this.storeB);
			this.fake.dropKey(this.storeB.runLeaseKey(RUN_ID));
			long epochA = holdLease(this.leaseA, this.storeA);
			assertThat(epochA).isGreaterThan(epochB);
			assertThat(this.leaseB.verifyHeld(this.storeB.runLeaseKey(RUN_ID), epochB))
				.isEqualTo(LeaseService.Hold.LOST);
			seedRun(RunSnapshot.CANCELLED);
			TerminalOutbox outbox = cancelledOutbox(epochB);
			assertNoBusinessWrite(() -> {
				RunStore.TerminalRepair repair = this.storeB.commitCancelledTerminalRepair(cancelledSnapshot(),
						UI_SNAPSHOT_JSON, outbox.snapshotVersion(), outbox.toJson());
				assertThat(repair.result()).isEqualTo(RunStore.TerminalRepairResult.READ_ONLY);
				assertThat(repair.outbox()).isNull();
			});
		}
	}

	private long holdLease(LeaseService lease, RunStore store) {
		lease.tryAcquireFenced(store.runLeaseKey(RUN_ID), store.fenceKey(RUN_ID),
				this.properties.getLease().getTtl()).orElseThrow();
		return store.heldRunEpoch(RUN_ID);
	}

	private void seedRun(String status) {
		String cancelled = RunSnapshot.CANCELLED.equals(status) ? ",\"cancelled\":true" : "";
		this.fake.strings.put(this.storeA.runKey(RUN_ID),
				"{\"runId\":\"" + RUN_ID + "\",\"sessionId\":\"" + SESSION_ID + "\",\"status\":\"" + status + "\""
						+ cancelled + "}");
		this.fake.strings.put(this.storeA.runStateKey(RUN_ID), status);
	}

	private void seedOutbox(TerminalOutbox outbox) {
		Map<String, String> table = new HashMap<>();
		table.put("payload", outbox.toJson());
		table.put("state", TerminalOutbox.PENDING);
		table.put("runEpoch", String.valueOf(outbox.runEpoch()));
		this.fake.hashTables.put(this.storeA.terminalOutboxKey(RUN_ID), table);
	}

	private void assertNoBusinessWrite(Runnable action) {
		String runBefore = this.fake.string(this.storeA.runKey(RUN_ID));
		String stateBefore = this.fake.string(this.storeA.runStateKey(RUN_ID));
		String fenceBefore = this.fake.string(this.storeA.fenceKey(RUN_ID));
		String outboxBefore = outboxPayload();
		action.run();
		assertThat(this.fake.string(this.storeA.runKey(RUN_ID))).as("拒写不得改 ai:run").isEqualTo(runBefore);
		assertThat(this.fake.string(this.storeA.runStateKey(RUN_ID))).as("拒写不得改 ai:runstate")
			.isEqualTo(stateBefore);
		assertThat(this.fake.string(this.storeA.fenceKey(RUN_ID))).as("拒写不得推进 fence").isEqualTo(fenceBefore);
		assertThat(outboxPayload()).as("拒写不得改 outbox").isEqualTo(outboxBefore);
		assertThat(this.fake.string(this.storeA.uiSnapshotKey(RUN_ID))).as("拒写不得补 UI 投影").isNull();
		assertThat(this.fake.string(this.storeA.uiSnapshotVersionKey(RUN_ID))).as("拒写不得推进 UI 版本").isNull();
	}

	private String outboxPayload() {
		Map<String, String> table = this.fake.hashTables.get(this.storeA.terminalOutboxKey(RUN_ID));
		return table == null ? null : table.get("payload");
	}

	private RunSnapshot cancelledSnapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(1L);
		snapshot.setStatus(RunSnapshot.CANCELLED);
		snapshot.setCancelled(true);
		return snapshot;
	}

	private TerminalOutbox cancelledOutbox(long epoch) {
		return new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, epoch, RunSnapshot.CANCELLED, 9L, entries(), false, 3L);
	}

	private List<TranscriptEntry> entries() {
		return new ArrayList<>(List.of(TranscriptEntries.user(RUN_ID, 1L, 2L, "问")));
	}

}
