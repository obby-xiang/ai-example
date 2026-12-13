package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UI 快照键 {@code ai:uisnap:} / {@code ai:uiver:} 的生命周期：同槽、同 TTL、随 run 删除、可读。
 */
class RunStoreUiSnapshotKeyTest {

	private static final String CONVERSATION_ID = "s-ui";

	private static final String RUN_ID = TestRunIds.of(CONVERSATION_ID, "ui-1");

	private final AiProperties properties = new AiProperties();

	@Test
	void uiSnapshotKeysAreRunScopedAndShareTheRunSlot() {
		RunStore store = new RunStore(new FakeLeaseRedis().redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			String snapshotKey = store.uiSnapshotKey(RUN_ID);
			String versionKey = store.uiSnapshotVersionKey(RUN_ID);

			assertThat(snapshotKey).isEqualTo("ai:uisnap:{c:" + CONVERSATION_ID + "}:" + RUN_ID);
			assertThat(versionKey).isEqualTo("ai:uiver:{c:" + CONVERSATION_ID + "}:" + RUN_ID);
			assertThat(FakeLeaseRedis.slot(snapshotKey))
				.as("UI 快照与 ai:run 同槽").isEqualTo(FakeLeaseRedis.slot(store.runKey(RUN_ID)));
			assertThat(FakeLeaseRedis.slot(versionKey))
				.as("UI 快照版本与 ai:run 同槽").isEqualTo(FakeLeaseRedis.slot(store.runKey(RUN_ID)));
		}
	}

	/**
	 * 前端执行令牌/认领一族的多键脚本（pending、UI 快照/版本、cancel、fence、run、claim）
	 * 必须全部落在 run 的会话槽上，否则 Mint/Claim 在 Cluster 下会 CROSSSLOT。
	 */
	@Test
	void frontendTokenKeysShareSlot() {
		RunStore store = new RunStore(new FakeLeaseRedis().redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			List<String> keys = List.of(store.pendingKey(RUN_ID), store.uiSnapshotKey(RUN_ID),
					store.uiSnapshotVersionKey(RUN_ID), CancellationRegistry.cancelKey(RUN_ID),
					store.fenceKey(RUN_ID), store.runKey(RUN_ID), store.claimKey(RUN_ID));

			assertThat(keys).allSatisfy(key -> assertThat(key).as("前端令牌键必须带会话槽")
				.contains("{c:" + CONVERSATION_ID + "}:" + RUN_ID));
			int slot = FakeLeaseRedis.slot(store.runKey(RUN_ID));
			assertThat(keys).allSatisfy(key -> assertThat(FakeLeaseRedis.slot(key)).as("同槽：%s", key)
				.isEqualTo(slot));
		}
	}

	@Test
	void renewSuspensionTtlRenewsUiSnapshotKeysWithTheRunTtl() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = store(fake);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(store.runKey(RUN_ID), "{}");
			fake.strings.put(store.uiSnapshotKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\"}");
			fake.strings.put(store.uiSnapshotVersionKey(RUN_ID), "3");

			store.renewSuspensionTtl(RUN_ID);

			Duration expected = this.properties.getEffectiveSessionContentTtl();
			assertThat(fake.expiry(store.uiSnapshotKey(RUN_ID)))
				.as("UI 快照与 ai:run 同额续期").isEqualTo(expected);
			assertThat(fake.expiry(store.uiSnapshotVersionKey(RUN_ID))).isEqualTo(expected);
			assertThat(fake.expiry(store.uiSnapshotKey(RUN_ID)))
				.isEqualTo(fake.expiry(store.runKey(RUN_ID)));
		}
	}

	@Test
	void deleteRunRemovesUiSnapshotKeysInTheSameDelete() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = store(fake);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(store.uiSnapshotKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\"}");
			fake.strings.put(store.uiSnapshotVersionKey(RUN_ID), "5");

			fake.resetCounters();
			store.deleteRun(RUN_ID);

			assertThat(fake.strings).doesNotContainKeys(store.uiSnapshotKey(RUN_ID), store.uiSnapshotVersionKey(RUN_ID));
			assertThat(fake.templateDeletes).as("仍是一条多键 DEL").hasValue(1);
			assertThat(fake.lastDeletedKeys).hasSize(16)
				.contains(store.uiSnapshotKey(RUN_ID), store.uiSnapshotVersionKey(RUN_ID),
						store.terminalOutboxKey(RUN_ID));
		}
	}

	@Test
	void readUiSnapshotReturnsStoredPayloadAndKeepsMissingDistinct() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = store(fake);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			assertThat(store.readUiSnapshot(RUN_ID)).as("缺失 = null").isNull();
			assertThat(store.readUiSnapshotVersion(RUN_ID)).isNull();
			fake.strings.put(store.uiSnapshotKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"9\"}");
			fake.strings.put(store.uiSnapshotVersionKey(RUN_ID), "9");

			assertThat(store.readUiSnapshot(RUN_ID)).contains("\"coveredSeq\":\"9\"");
			assertThat(store.readUiSnapshotVersion(RUN_ID)).isEqualTo(9L);

			store.deleteUiSnapshot(RUN_ID);

			assertThat(store.readUiSnapshot(RUN_ID)).isNull();
			assertThat(store.readUiSnapshotVersion(RUN_ID)).isNull();
		}
	}

	@Test
	void readUiSnapshotVersionRejectsCorruptedValue() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = store(fake);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(store.uiSnapshotVersionKey(RUN_ID), "not-a-version");

			assertThatThrownBy(() -> store.readUiSnapshotVersion(RUN_ID))
				.as("损坏的版本键不得伪装成缺失")
				.isInstanceOf(AiStateUnavailableException.class);
		}
	}

	private RunStore store(FakeLeaseRedis fake) {
		return new RunStore(fake.redis, this.properties);
	}

}
