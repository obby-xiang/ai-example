package com.example.configmgr.ai.run;

import java.util.List;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>RT-21：HELD-but-fence-ahead 也是"没有续跑权"</b>。
 *
 * <h2>缺陷形态</h2>
 * {@code authority} 只回答"本实例的租约视图还在不在"。租约 TTL 到期、新实例接管并写过快照之后，
 * 旧实例的续租还没到点（续租间隔内）仍是 {@code HELD} —— 于是它继续写台账、抬业务号，
 * 与新主人<b>同时推进同一轮</b>（台账里出现两条"已执行"、业务号被旧主人推进）。
 *
 * <h2>当前口径</h2>
 * 统一写门 {@link RunStore#isWritePermitted(String, String)}：只读（LOST/UNAVAILABLE）<b>或</b>
 * fence 已越过本进程 epoch ⇒ 拒写；{@code epoch == 0}（无租约语义）保持普通写；fence 读不出来按
 * "无法确认"拒写。台账追加、业务号抬升（以及出帧归档前的写出器判据）都走这一条门。
 */
class RunStoreFenceAheadWriteGateTest {

	private static final String SESSION_ID = "s-fence-gate";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "fence-gate");

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final LeaseService leaseA = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-a");

	private final LeaseService leaseB = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-b");

	private final RunStore storeA = new RunStore(this.fake.redis, this.properties, this.leaseA);

	private final RunStore storeB = new RunStore(this.fake.redis, this.properties, this.leaseB);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable tenantScope;

	@BeforeEach
	void enterIdentity() {
		this.tenantScope = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void leaveIdentity() {
		if (this.tenantScope != null) {
			this.tenantScope.close();
		}
	}

	@Test
	void fenceAheadDriverIsRefusedForLedgerAndSeqFloor() {
		// A 持租并落一次快照（fence=epochA）；随后 A 的租约过期，B 接管并写快照（fence=epochB>epochA）。
		// A 的续租还没到点 ⇒ A 仍是 HELD（这正是 RT-21 的窗口）。
		seed();
		LeaseService.Lease a = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byA = this.storeA.get(RUN_ID);
		byA.setStatus(RunSnapshot.SUSPENDED);
		this.storeA.save(byA);
		this.fake.dropKey(this.storeA.runLeaseKey(RUN_ID));
		this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byB = this.storeB.get(RUN_ID);
		byB.setStatus(RunSnapshot.SUSPENDED);
		this.storeB.save(byB);
		assertThat(this.storeA.fenceEpoch(RUN_ID)).as("fence 已被新主人推进").isGreaterThan(a.epoch());
		assertThat(this.storeA.runLeaseAuthority(RUN_ID))
			.as("A 的租约视图还在（续租未到点）⇒ 仍是 HELD，正是本缺陷的窗口")
			.isEqualTo(LeaseService.LeaseAuthority.HELD);

		assertThat(this.storeA.isWritePermitted(RUN_ID, "fence gate"))
			.as("HELD + fence 越过本进程 epoch ⇒ 没有续跑权").isFalse();
		assertThat(this.storeB.isWritePermitted(RUN_ID, "fence gate")).as("新主人在 fence 之内").isTrue();

		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-fence-ahead");
		pending.setName("start_export");
		pending.setExecutedBy("inst-a");

		this.storeA.appendLedger(RUN_ID, pending, "stale-result");
		this.storeA.ensureIssuedSeqAtLeast(RUN_ID, 99L);

		assertThat(this.storeA.ledger(RUN_ID)).as("fence 已过本实例 epoch ⇒ 不得写台账").isEmpty();
		assertThat(this.storeA.lastIssuedSeq(RUN_ID)).as("fence 已过本实例 epoch ⇒ 不得抬业务号").isZero();

		// 新主人照常写：拒绝必须只针对旧 epoch，不能把整条路径关掉。
		this.storeB.appendLedger(RUN_ID, pending, "fresh-result");
		this.storeB.ensureIssuedSeqAtLeast(RUN_ID, 5L);
		assertThat(this.storeB.ledger(RUN_ID)).hasSize(1);
		assertThat(this.storeB.lastIssuedSeq(RUN_ID)).isEqualTo(5L);
	}

	@Test
	void heldAndFenceNotAheadStillWritesEverything() {
		// 回归护栏：正常持租（fence == epoch）时写门与写路径都必须照常放行。
		seed();
		this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot mine = this.storeA.get(RUN_ID);
		mine.setStatus(RunSnapshot.RUNNING);
		this.storeA.save(mine);
		assertThat(this.storeA.runLeaseAuthority(RUN_ID)).isEqualTo(LeaseService.LeaseAuthority.HELD);
		assertThat(this.storeA.isWritePermitted(RUN_ID, "normal write")).isTrue();

		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-ok");
		pending.setName("start_export");
		pending.setExecutedBy("inst-a");
		this.storeA.appendLedger(RUN_ID, pending, "ok");
		this.storeA.ensureIssuedSeqAtLeast(RUN_ID, 7L);

		assertThat(this.storeA.ledger(RUN_ID)).hasSize(1);
		assertThat(this.storeA.lastIssuedSeq(RUN_ID)).isEqualTo(7L);
	}

	/**
	 * B3c·R31 迁移后回归：run/lease/fence 键改为会话槽 {@code {c:<cid>}:<runId>}，
	 * "新主人已推进 fence、旧主人仍 HELD"的窗口必须继续拒写。
	 */
	@Test
	void fenceAheadStillRejectsAfterMigration() {
		seed();
		LeaseService.Lease a = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byA = this.storeA.get(RUN_ID);
		byA.setStatus(RunSnapshot.SUSPENDED);
		this.storeA.save(byA);
		this.fake.dropKey(this.storeA.runLeaseKey(RUN_ID));
		this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byB = this.storeB.get(RUN_ID);
		byB.setStatus(RunSnapshot.SUSPENDED);
		this.storeB.save(byB);

		assertThat(this.storeA.runKey(RUN_ID))
			.as("迁移后 run 键只带会话槽").isEqualTo("ai:run:{c:" + SESSION_ID + "}:" + RUN_ID);
		assertThat(this.storeA.runLeaseKey(RUN_ID))
			.as("租约键与快照同会话槽").contains("{c:" + SESSION_ID + "}:" + RUN_ID);
		assertThat(FakeLeaseRedis.slot(this.storeA.runKey(RUN_ID)))
			.as("快照与 fence 同槽").isEqualTo(FakeLeaseRedis.slot(this.storeA.fenceKey(RUN_ID)));

		assertThat(this.storeA.fenceEpoch(RUN_ID)).as("fence 已被新主人推进").isGreaterThan(a.epoch());
		assertThat(this.storeA.runLeaseAuthority(RUN_ID))
			.as("A 的租约视图还在（续租未到点）⇒ 仍是 HELD").isEqualTo(LeaseService.LeaseAuthority.HELD);
		assertThat(this.storeA.isWritePermitted(RUN_ID, "fence gate after migration"))
			.as("HELD + fence 越过本进程 epoch ⇒ 没有续跑权").isFalse();

		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-fence-ahead-migration");
		pending.setName("start_export");
		pending.setExecutedBy("inst-a");
		this.storeA.appendLedger(RUN_ID, pending, "stale-result");
		this.storeA.ensureIssuedSeqAtLeast(RUN_ID, 99L);

		assertThat(this.storeA.ledger(RUN_ID)).as("迁移后旧 epoch 仍不得写台账").isEmpty();
		assertThat(this.storeA.lastIssuedSeq(RUN_ID)).as("迁移后旧 epoch 仍不得抬业务号").isZero();

		this.storeB.appendLedger(RUN_ID, pending, "fresh-result");
		this.storeB.ensureIssuedSeqAtLeast(RUN_ID, 5L);
		assertThat(this.storeB.ledger(RUN_ID)).as("拒绝只针对旧 epoch").hasSize(1);
		assertThat(this.storeB.lastIssuedSeq(RUN_ID)).isEqualTo(5L);
	}

	/**
	 * <b>acquire 原子推 fence</b>：新租约创建成功的那一刻，旧 epoch 即被围栏。
	 *
	 * <p>旧行为只在旧主首写/新主 save 时才推进 fence；新主已取号但尚未首写的窗口里，旧主仍能
	 * 通过写门。本用例把「取号与 fence 同一脚本步」钉死：旧 E 写门/fenced save 被拒，新 E+1
	 * 可写，同主重入不推进。
	 */
	@Test
	void newLeaseRaisesFenceAtomically() {
		seed();
		LeaseService.Lease oldOwner = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot beforeTakeover = this.storeA.get(RUN_ID);
		beforeTakeover.setStatus(RunSnapshot.SUSPENDED);
		assertThat(this.storeA.isStatusSavedUnlessCancelled(beforeTakeover))
			.as("旧主先写一次，建立 fence = E").isTrue();
		assertThat(this.storeA.fenceEpoch(RUN_ID)).isEqualTo(oldOwner.epoch());

		this.fake.dropKey(this.storeA.runLeaseKey(RUN_ID));
		LeaseService.Lease newOwner = this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(newOwner.epoch()).as("新租约号 = E+1").isEqualTo(oldOwner.epoch() + 1);
		assertThat(this.storeB.fenceEpoch(RUN_ID))
			.as("创建新租约即把 fence 推到新 epoch").isEqualTo(newOwner.epoch());
		assertThat(this.fake.expiry(this.storeB.fenceKey(RUN_ID)))
			.as("fence TTL 与计数器 TTL 一致")
			.isEqualTo(this.fake.expiry(this.storeB.runLeaseEpochKey(RUN_ID)));

		assertThat(this.storeA.runLeaseAuthority(RUN_ID))
			.as("旧主的进程内视图仍是 HELD（正是旧实现可继续写的窗口）")
			.isEqualTo(LeaseService.LeaseAuthority.HELD);
		assertThat(this.storeA.isWritePermitted(RUN_ID, "old epoch"))
			.as("fence 已越过旧 epoch ⇒ 写门拒绝").isFalse();
		RunSnapshot staleWrite = this.storeA.get(RUN_ID);
		staleWrite.setStatus(RunSnapshot.RUNNING);
		assertThat(this.storeA.isStatusSavedUnlessCancelled(staleWrite))
			.as("旧 E 的 fenced save 被拒").isFalse();
		assertThat(this.storeA.get(RUN_ID).getStatus())
			.as("被拒写不得落库").isEqualTo(RunSnapshot.SUSPENDED);

		RunSnapshot freshWrite = this.storeB.get(RUN_ID);
		freshWrite.setStatus(RunSnapshot.RUNNING);
		assertThat(this.storeB.isWritePermitted(RUN_ID, "new epoch"))
			.as("新 E+1 在 fence 之内 ⇒ 可写").isTrue();
		assertThat(this.storeB.isStatusSavedUnlessCancelled(freshWrite))
			.as("新 E+1 的 fenced save 成功").isTrue();

		LeaseService.Lease reentrant = this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		LeaseService.Lease sameOwnerHit = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(), "inst-b")
			.tryAcquireFenced(this.storeB.runLeaseKey(RUN_ID), this.storeB.fenceKey(RUN_ID),
				this.properties.getLease().getTtl()).orElseThrow();
		LeaseService.AcquireResult otherOwnerHit = new LeaseService(this.fake.redis, this.properties,
				new FakeRenewScheduler(), "inst-c")
			.acquireFenced(this.storeB.runLeaseKey(RUN_ID), this.storeB.fenceKey(RUN_ID),
				this.properties.getLease().getTtl());
		assertThat(reentrant.epoch()).as("同主重入不推进").isEqualTo(newOwner.epoch());
		assertThat(sameOwnerHit.epoch()).as("有效租约脚本命中不推进").isEqualTo(newOwner.epoch());
		assertThat(otherOwnerHit.outcome()).as("他主命中有效租约 ⇒ 只能看到占用")
			.isEqualTo(LeaseService.AcquireOutcome.HELD_ELSEWHERE);
		assertThat(otherOwnerHit.created()).isFalse();
		assertThat(this.storeB.fenceEpoch(RUN_ID))
			.as("重入/命中都不得推进 fence").isEqualTo(newOwner.epoch());
		assertThat(this.fake.string(this.storeB.runLeaseEpochKey(RUN_ID)))
			.as("重入/命中都不得改号").isEqualTo(String.valueOf(newOwner.epoch()));
	}

	@Test
	void storeWithoutLeaseFacilityKeepsThePlainWritePath() {
		// E3 红线：无租约设施（单测/降级装配）不读 fence、不拒写。
		RunStore noFacility = new RunStore(this.fake.redis, this.properties);
		noFacility.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("hi")), this.codec,
				7L, "model-x", new RunSnapshot.FrozenParams(null, null, null, false), "client-test", "请求文本",
				1_000L);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-nofacility");
		pending.setName("start_export");
		pending.setExecutedBy("inst-x");
		assertThat(noFacility.isWritePermitted(RUN_ID, "no facility")).isTrue();
		noFacility.appendLedger(RUN_ID, pending, "ok");
		noFacility.ensureIssuedSeqAtLeast(RUN_ID, 3L);

		assertThat(noFacility.ledger(RUN_ID)).hasSize(1);
		assertThat(noFacility.lastIssuedSeq(RUN_ID)).isEqualTo(3L);
	}

	private void seed() {
		this.storeA.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("hi")), this.codec,
				7L, "model-x", new RunSnapshot.FrozenParams(null, null, null, false), "client-test", "请求文本",
				1_000L);
	}

}
