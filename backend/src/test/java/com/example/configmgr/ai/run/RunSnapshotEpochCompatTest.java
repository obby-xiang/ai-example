package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code RunSnapshot.runEpoch} 的生产读边界：必须存在且为非负合法整数，显式 0 合法。
 */
class RunSnapshotEpochCompatTest {

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private static final String RUN_ID = "r-epoch";

	private static final String SESSION_ID = "s-1";

	private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

	private final String key = RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT_ID, USER_ID, RUN_ID);

	private final RunStore store = new RunStore(this.redis, new AiProperties());

	@BeforeEach
	void setUp() {
		when(this.redis.opsForValue()).thenReturn(this.valueOps);
	}

	@Test
	void missingOrInvalidRunEpochFailsClosedAtSnapshotReadBoundary() throws Exception {
		ObjectNode base = baseSnapshot();
		((ObjectNode) base).remove("runEpoch");
		assertRejected(base, "missing runEpoch");

		for (JsonNode invalid : new JsonNode[] {
				this.mapper.nullNode(),
				this.mapper.getNodeFactory().textNode(""),
				this.mapper.getNodeFactory().textNode("  "),
				this.mapper.getNodeFactory().textNode("1.5"),
				this.mapper.getNodeFactory().textNode("abc"),
				this.mapper.getNodeFactory().textNode("-1"),
				this.mapper.getNodeFactory().textNode("9223372036854775808"),
				this.mapper.getNodeFactory().numberNode(1.5),
				this.mapper.getNodeFactory().numberNode(-2)}) {
			ObjectNode node = base.deepCopy();
			node.set("runEpoch", invalid);
			assertRejected(node, "invalid runEpoch " + invalid);
		}
	}

	@Test
	void explicitZeroAndPositiveEpochSurviveRoundTripAndEvidenceView() throws Exception {
		ObjectNode zero = baseSnapshot();
		zero.put("runEpoch", "0");
		when(this.valueOps.get(this.key)).thenReturn(this.mapper.writeValueAsString(zero));
		RunSnapshot zeroBack = this.store.get(RUN_ID, TENANT_ID, USER_ID);
		assertThat(zeroBack.getRunEpoch()).isZero();

		ObjectNode positive = baseSnapshot();
		positive.put("runEpoch", "7");
		when(this.valueOps.get(this.key)).thenReturn(this.mapper.writeValueAsString(positive));
		RunSnapshot back = this.store.get(RUN_ID, TENANT_ID, USER_ID);
		assertThat(back.getRunEpoch()).isEqualTo(7L);
		Map<String, Object> map = back.asMap();
		assertThat(map).containsEntry("runEpoch", "7");
	}

	private ObjectNode baseSnapshot() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setLanguage("ZH");
		ObjectNode node = (ObjectNode) this.mapper.readTree(this.mapper.writeValueAsString(snapshot));
		node.put("runEpoch", "0");
		return node;
	}

	private void assertRejected(ObjectNode node, String label) throws Exception {
		when(this.valueOps.get(this.key)).thenReturn(this.mapper.writeValueAsString(node));
		assertThatThrownBy(() -> this.store.get(RUN_ID, TENANT_ID, USER_ID))
				.as(label)
				.isInstanceOf(IllegalStateException.class);
	}

}
