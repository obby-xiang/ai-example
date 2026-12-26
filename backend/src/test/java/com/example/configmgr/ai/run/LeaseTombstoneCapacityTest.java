package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LeaseService} 本地墓碑的固定容量与满额实例级 fail-closed。
 *
 * <p>容量上限为 4096（{@code MAX_ENDED_TOMBSTONES}）。满额后不淘汰、不按时间清理，
 * 而是拒绝新墓碑并让实例对"无墓碑/无视图"的键一律只读；已有的 LOST 墓碑与 HELD 视图不受影响。
 * 这条用例把"不得按时间/LRU 自动把 LOST 变可写、不削弱 fence"钉住。
 */
class LeaseTombstoneCapacityTest {

	private static final int CAPACITY = 4096;

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-a");

	@Test
	void fullTombstoneTableFailsClosedWithoutEvictingLostOrWeakeningHeld() {
		String heldKey = "ai:lease:run:{1:101}:run:held";
		String heldFence = "ai:fence:run:{1:101}:run:held";
		assertThat(this.lease.acquireFenced(heldKey, heldFence, Duration.ofSeconds(30), "inst-a").outcome())
				.isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

		for (int index = 0; index < CAPACITY; index++) {
			String key = "ai:lease:run:{1:101}:run:cap-" + index;
			assertThat(this.lease.verifyHeld(key, 1L)).isEqualTo(LeaseService.Hold.LOST);
		}
		assertThat(this.lease.endedTombstones()).isEqualTo(CAPACITY);
		assertThat(this.lease.isEndedTombstoneOverflowed()).isFalse();

		// 第 4097 条无法登记：拒绝墓碑 + 实例级 fail-closed（不是淘汰最旧的一条）。
		String rejectedKey = "ai:lease:run:{1:101}:run:cap-overflow";
		assertThat(this.lease.verifyHeld(rejectedKey, 1L)).isEqualTo(LeaseService.Hold.LOST);
		assertThat(this.lease.isEndedTombstoneOverflowed()).isTrue();
		assertThat(this.lease.endedTombstones()).isEqualTo(CAPACITY);

		assertThat(this.lease.authority(rejectedKey)).as("被拒绝墓碑的键必须只读，绝不回落到可写")
				.isEqualTo(LeaseService.LeaseAuthority.UNAVAILABLE);
		assertThat(this.lease.authority("ai:lease:run:{1:101}:run:never-seen")).as("实例级 fail-closed 覆盖未知键")
				.isEqualTo(LeaseService.LeaseAuthority.UNAVAILABLE);
		assertThat(this.lease.authority("ai:lease:run:{1:101}:run:cap-0")).as("既有 LOST 墓碑仍是终局")
				.isEqualTo(LeaseService.LeaseAuthority.LOST);
		assertThat(this.lease.authority(heldKey)).as("HELD 视图不受容量耗尽影响，fence 语义不削弱")
				.isEqualTo(LeaseService.LeaseAuthority.HELD);
	}
}
