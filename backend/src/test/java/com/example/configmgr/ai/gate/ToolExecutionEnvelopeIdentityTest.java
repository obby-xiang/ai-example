package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.tenant.RequestContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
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
		Map<String, Object> carried = validMap();
		carried.put("runId", "run-envelope-empty-maps");
		carried.put("context", "not-a-map");
		carried.put("requestExtraBody", List.of("not-a-map"));

		ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(
				Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried));

		assertThat(envelope).isNotNull();
		assertThat(envelope.context()).isEmpty();
		assertThat(envelope.requestExtraBody()).isEmpty();
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> envelope.context().put("x", "y"))
				.isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	void mapWithoutTenantOrUserIdentityIsRejectedInsteadOfDefaultingToZero() {
		Map<String, Object> missingBoth = validMap();
		missingBoth.remove("tenantId");
		missingBoth.remove("userId");
		assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, missingBoth)))
				.as("缺 tenantId 与 userId 的 Map 信封不得默认成 0/0").isNull();

		Map<String, Object> missingTenant = validMap();
		missingTenant.remove("tenantId");
		assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, missingTenant)))
				.as("缺 tenantId 的 Map 信封不合格").isNull();

		Map<String, Object> missingUser = validMap();
		missingUser.remove("userId");
		assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, missingUser)))
				.as("缺 userId 的 Map 信封不合格").isNull();

		Map<String, Object> nullTenant = validMap();
		nullTenant.put("tenantId", null);
		assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, nullTenant)))
				.as("显式 null tenantId 不合格").isNull();

		Map<String, Object> nullUser = validMap();
		nullUser.put("userId", null);
		assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, nullUser)))
				.as("显式 null userId 不合格").isNull();
	}

	@Test
	void mapWithNonIntegerOrOverflowIdentityIsRejectedInsteadOfTruncating() {
		List<Object> invalidValues = List.of("1.5", 1.5d, 1.5f, true, "", "  ", "abc",
				"9223372036854775808", new BigInteger("9223372036854775808"), new BigDecimal("1.5"),
				Double.NaN, Double.POSITIVE_INFINITY);
		for (Object invalid : invalidValues) {
			Map<String, Object> badTenant = validMap();
			badTenant.put("tenantId", invalid);
			assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, badTenant)))
					.as("非法 tenantId %s 必须判为坏信封", invalid).isNull();

			Map<String, Object> badUser = validMap();
			badUser.put("userId", invalid);
			assertThat(ToolExecutionEnvelope.fromToolContext(Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, badUser)))
					.as("非法 userId %s 必须判为坏信封", invalid).isNull();
		}
	}

	@Test
	void mapPreservesExplicitZeroAndNegativeIdentity() {
		Map<String, Object> numeric = validMap();
		numeric.put("tenantId", 0);
		numeric.put("userId", -7);
		ToolExecutionEnvelope fromNumbers = ToolExecutionEnvelope.fromToolContext(
				Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, numeric));
		assertThat(fromNumbers).isNotNull();
		assertThat(fromNumbers.tenantId()).isEqualTo(0L);
		assertThat(fromNumbers.userId()).isEqualTo(-7L);

		Map<String, Object> textual = validMap();
		textual.put("tenantId", "0");
		textual.put("userId", "-7");
		ToolExecutionEnvelope fromStrings = ToolExecutionEnvelope.fromToolContext(
				Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, textual));
		assertThat(fromStrings).isNotNull();
		assertThat(fromStrings.tenantId()).isEqualTo(0L);
		assertThat(fromStrings.userId()).isEqualTo(-7L);
	}

	@Test
	void snapshotWithoutIdentityDoesNotProduceAnOwnerlessEnvelope() throws Exception {
		RunSnapshot missingIdentity = AiJsonUtils.OBJECT_MAPPER.readValue(
				"{\"runId\":\"run-envelope-no-identity\",\"sessionId\":\"s-envelope\",\"status\":\"RUNNING\","
						+ "\"language\":\"ZH\"}",
				RunSnapshot.class);

		assertThat(ToolExecutionEnvelope.fromSnapshot(missingIdentity, 0L))
				.as("快照缺身份不得构造无主执行信封").isNull();
	}

	@Test
	void constructorRejectsNullIdentityButAcceptsExplicitZeroAndNegativeValues() {
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ToolExecutionEnvelope(
				"run-envelope-null", "s", null, -1L, null, "m", Map.of(), null, 0, 0, 0L, 0, 0L, "c", 0L,
				Map.of(), true, RequestContext.ZH))
			.as("构造器拒绝 null tenantId").isInstanceOf(IllegalArgumentException.class);
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ToolExecutionEnvelope(
				"run-envelope-null", "s", 0L, null, null, "m", Map.of(), null, 0, 0, 0L, 0, 0L, "c", 0L,
				Map.of(), true, RequestContext.ZH))
			.as("构造器拒绝 null userId").isInstanceOf(IllegalArgumentException.class);

		org.assertj.core.api.Assertions.assertThatCode(() -> new ToolExecutionEnvelope(
				"run-envelope-zero", "s", 0L, -7L, null, "m", Map.of(), null, 0, 0, 0L, 0, 0L, "c", 0L,
				Map.of(), true, RequestContext.ZH)).doesNotThrowAnyException();
		ToolExecutionEnvelope envelope = new ToolExecutionEnvelope(
				"run-envelope-zero", "s", 0L, -7L, null, "m", Map.of(), null, 0, 0, 0L, 0, 0L, "c", 0L,
				Map.of(), true, RequestContext.ZH);
		assertThat(envelope.tenantId()).isEqualTo(0L);
		assertThat(envelope.userId()).isEqualTo(-7L);
	}

	private static Map<String, Object> validMap() {
		Map<String, Object> carried = new LinkedHashMap<>();
		carried.put("runId", "run-envelope-map-identity");
		carried.put("sessionId", "s-envelope");
		carried.put("tenantId", 9001L);
		carried.put("userId", -1L);
		carried.put("createdBy", "instance-a");
		carried.put("createdAtMs", 1234L);
		carried.put("requestExtraBodyPresent", true);
		carried.put("language", "ZH");
		return carried;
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
