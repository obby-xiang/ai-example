package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code RecoveryChain.NotifyVerifyState} 的租户/用户身份必须区分缺失与显式数值：
 * 缺字段或显式 null 属于损坏链（反序列化失败后进入现有 invalid-chain 丢弃路径），
 * 显式 0、负数仍是有效身份。
 */
class RecoveryChainIdentityTest {

	private static final String RUN_ID = "run-recovery-chain-identity";

	private static final String OWNER = "instance-a";

	private static final long EPOCH = 7L;

	@Test
	void notifyChainJsonWithMissingOrNullIdentityIsRejected() throws Exception {
		ObjectNode base = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
				validNotifyChain().toJson());

		ObjectNode missingBoth = base.deepCopy();
		((ObjectNode) missingBoth.get("notifyState")).remove("tenantId");
		((ObjectNode) missingBoth.get("notifyState")).remove("userId");
		assertThatThrownBy(() -> RecoveryChain.fromJson(missingBoth.toString()))
			.as("缺 tenantId/userId 的 notifyState 必须解码失败").isInstanceOf(Exception.class);

		ObjectNode missingTenant = base.deepCopy();
		((ObjectNode) missingTenant.get("notifyState")).remove("tenantId");
		assertThatThrownBy(() -> RecoveryChain.fromJson(missingTenant.toString()))
			.as("缺 tenantId 的 notifyState 必须解码失败").isInstanceOf(Exception.class);

		ObjectNode missingUser = base.deepCopy();
		((ObjectNode) missingUser.get("notifyState")).remove("userId");
		assertThatThrownBy(() -> RecoveryChain.fromJson(missingUser.toString()))
			.as("缺 userId 的 notifyState 必须解码失败").isInstanceOf(Exception.class);

		ObjectNode nullTenant = base.deepCopy();
		((ObjectNode) nullTenant.get("notifyState")).putNull("tenantId");
		assertThatThrownBy(() -> RecoveryChain.fromJson(nullTenant.toString()))
			.as("显式 null tenantId 的 notifyState 必须解码失败").isInstanceOf(Exception.class);

		ObjectNode nullUser = base.deepCopy();
		((ObjectNode) nullUser.get("notifyState")).putNull("userId");
		assertThatThrownBy(() -> RecoveryChain.fromJson(nullUser.toString()))
			.as("显式 null userId 的 notifyState 必须解码失败").isInstanceOf(Exception.class);
	}

	@Test
	void notifyChainPreservesExplicitZeroAndNegativeIdentity() throws Exception {
		long dueAtMs = System.currentTimeMillis() + 30_000L;
		RecoveryChain chain = RecoveryChain.notifyVerify(0L, -7L, RUN_ID, OWNER, EPOCH, dueAtMs, 0, 0, false);

		RecoveryChain decoded = RecoveryChain.fromJson(chain.toJson());

		assertThat(decoded.isValid()).isTrue();
		assertThat(decoded.notifyState().tenantId()).isEqualTo(0L);
		assertThat(decoded.notifyState().userId()).isEqualTo(-7L);
		assertThat(decoded.notifyState().runId()).isEqualTo(RUN_ID);
		assertThat(decoded.notifyState().owner()).isEqualTo(OWNER);
		assertThat(decoded.notifyState().epoch()).isEqualTo(EPOCH);
	}

	private static RecoveryChain validNotifyChain() {
		return RecoveryChain.notifyVerify(990_001L, 101L, RUN_ID, OWNER, EPOCH,
				System.currentTimeMillis() + 30_000L, 0, 0, false);
	}

}
