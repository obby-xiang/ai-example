package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.tenant.RequestContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行信封的身份字段（租户任务3）：官方工具线程在快照读不到时要靠信封恢复<b>本轮身份</b>。
 *
 * <p>锁三件事：① 从快照冻结时带上 {@code tenantId/userId}；② 经 Map 承载（跨进程/序列化形态）
 * 不丢；③ 恢复出的快照带着同一份身份（不是当前线程身份，也不是默认租户）。
 */
class ToolExecutionEnvelopeIdentityTest {

	@Test
	void isRestorableByTreatsNullInstanceIdAsNotRestorableAndSameInstanceAsRestorable() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-envelope-restore");
		snapshot.setSessionId("s-envelope-restore");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedBy("instance-a");
		snapshot.setCreatedAtMs(1L);
		ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(withLanguage(snapshot), 1L);

		assertThat(envelope.isRestorableBy("run-envelope-restore", "instance-a")).isTrue();
		assertThat(envelope.isRestorableBy("run-envelope-restore", null)).as("instanceId null ⇒ 不可恢复").isFalse();
		assertThat(envelope.isRestorableBy("other-run", "instance-a")).as("runId 不同 ⇒ 不可恢复").isFalse();
		assertThat(envelope.isRestorableBy("run-envelope-restore", "instance-b")).as("非本实例创建 ⇒ 不可恢复").isFalse();
	}

	@Test
	void isForRunMatchesOnlyRunIdAcrossInstances() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-envelope-for-run");
		snapshot.setSessionId("s-envelope-for-run");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedBy("instance-a");
		snapshot.setCreatedAtMs(1L);
		ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(withLanguage(snapshot), 1L);

		assertThat(envelope.isForRun("run-envelope-for-run")).isTrue();
		assertThat(envelope.isForRun("other-run")).isFalse();
		assertThat(envelope.isForRun(null)).isFalse();
		assertThat(envelope.isRestorableBy("run-envelope-for-run", "instance-a")).isTrue();
		assertThat(envelope.isRestorableBy("run-envelope-for-run", "instance-b"))
			.as("缺失快照重建仍只认本实例创建").isFalse();
	}

	@Test
	void snapshotAndMapRoundTripPreserveTenantIdentity() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("run-envelope-identity");
		snapshot.setSessionId("s-envelope");
		snapshot.setTenantId(9001L);
		snapshot.setUserId(-1L);
		snapshot.setCreatedBy("instance-a");
		snapshot.setCreatedAtMs(1234L);
		snapshot.freezeRequestExtraBody(Map.of());

		ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(withLanguage(snapshot), 7L);

		assertThat(envelope).isNotNull();
		assertThat(envelope.tenantId()).isEqualTo(9001L);
		assertThat(envelope.userId()).isEqualTo(-1L);
		assertThat(jsonOf(envelope.toSnapshot()).path("language").asText())
				.as("恢复出的快照必须带记录语言")
				.isEqualTo(RequestContext.ZH);
		assertThat(envelope.toSnapshot().getTenantId()).as("恢复出的快照必须带同一份租户").isEqualTo(9001L);
		assertThat(envelope.toSnapshot().getUserId()).as("负 userId -1 原样带回，不当成缺失").isEqualTo(-1L);

		Map<String, Object> carried = new LinkedHashMap<>();
		carried.put("runId", envelope.runId());
		carried.put("sessionId", envelope.sessionId());
		carried.put("tenantId", envelope.tenantId());
		carried.put("userId", envelope.userId());
		carried.put("createdBy", envelope.createdBy());
		carried.put("createdAtMs", envelope.createdAtMs());
		carried.put("requestExtraBodyPresent", true);
		carried.put("language", "ZH");
		Map<String, Object> toolContext = Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried);

		ToolExecutionEnvelope fromMap = ToolExecutionEnvelope.fromToolContext(toolContext);

		assertThat(fromMap).isNotNull();
		assertThat(fromMap.tenantId()).isEqualTo(9001L);
		assertThat(fromMap.userId()).isEqualTo(-1L);
		assertThat(jsonOf(fromMap.toSnapshot()).path("language").asText())
				.isEqualTo(RequestContext.ZH);
		assertThat(fromMap.toSnapshot().getTenantId()).isEqualTo(9001L);
		assertThat(fromMap.toSnapshot().getUserId()).isEqualTo(-1L);
	}

	/**
	 * {@code requestExtraBodyPresent} 是当前协议的必需字段：Map 形态缺它即坏信封，
	 * 不得冒充 present=false 去继承当前扩展。
	 */
	@Test
	void mapWithoutRequestExtensionPresenceIsRejected() {
		Map<String, Object> carried = new LinkedHashMap<>();
		carried.put("runId", "run-envelope-no-presence");
		carried.put("tenantId", 9001L);
		carried.put("userId", -1L);
		carried.put("createdBy", "instance-a");

		assertThat(ToolExecutionEnvelope.fromToolContext(
				Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried))).isNull();
	}

	@Test
	void missingOrNonMapOptionalFieldsBecomeEmptyImmutableMaps() {
		Map<String, Object> carried = new LinkedHashMap<>();
		carried.put("runId", "run-envelope-empty-maps");
		carried.put("createdBy", "instance-a");
		carried.put("requestExtraBodyPresent", true);
		carried.put("language", "ZH");
		carried.put("context", "not-a-map");
		carried.put("requestExtraBody", java.util.List.of("not-a-map"));

		ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(
				Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried));

		assertThat(envelope).isNotNull();
		assertThat(envelope.context()).isEmpty();
		assertThat(envelope.requestExtraBody()).isEmpty();
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> envelope.context().put("x", "y"))
				.isInstanceOf(UnsupportedOperationException.class);
	}

	private static JsonNode jsonOf(Object value) throws Exception {
		return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));
	}

	private static RunSnapshot withLanguage(RunSnapshot snapshot) throws Exception {
		ObjectNode node = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
				AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		node.put("language", RequestContext.ZH);
		return AiJsonUtils.OBJECT_MAPPER.readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node),
				RunSnapshot.class);
	}

}
