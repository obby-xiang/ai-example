package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.job.service.JobWatchdog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * <b>跨租户同 runId 的取消归属</b>（真实 {@link RunStore} + 真实 {@link CancellationRegistry} + 真实键形）。
 *
 * <h2>被钉住的两条</h2>
 * <ol>
 * <li><b>无归属 ⇒ 无取消副作用</b>：{@code POST /cancel/{runId}} 在快照不属于当前身份时必须以
 *     {@code 404 UNKNOWN_RUN} 拒绝，且<b>不得</b>留下取消旗标——取消是会中断执行的副作用，
 *     不能靠"知道别人的 cid + runId"触发；</li>
 * <li><b>知道 cid+runId 也不能接管</b>：runId 自带会话、键落在会话槽上，另一个身份拿到完整
 *     cid+runId 仍不能取消、不能改快照；只有记录身份本人能取消自己的轮次。</li>
 * </ol>
 */
class CancelCrossTenantSameRunIdTest {

	private static final String SESSION_A = "s-cancel-a";

	private static final String RUN_ID = TestRunIds.of(SESSION_A, "cancel-shared");

	private static final String SESSION_B = "s-cancel-b";

	private static final String RUN_B = TestRunIds.of(SESSION_B, "cancel-b");

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 202L;

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final CancellationRegistry cancellations = new CancellationRegistry(this.fake.redis, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void cancelWithoutOwnershipHasNoSideEffectEvenForAnExistingForeignRun() {
		seedRun(TENANT_A, USER_A, SESSION_A, RUN_ID);

		ResponseEntity<?> response;
		CancellationRegistry.CancelState stateForB;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			response = controller().cancel(RUN_ID);
			stateForB = this.cancellations.cancelState(RUN_ID);
		}

		assertThat(response.getStatusCode().value()).as("无归属的取消必须被拒绝").isEqualTo(404);
		assertThat(response.getBody()).as("不得回显取消成功").isEqualTo(
				Map.of("code", com.example.configmgr.common.ErrorCodes.UNKNOWN_RUN, "runId", RUN_ID, "cancelled", false));
		assertThat(stateForB).as("拒绝时不得留下取消旗标")
			.isEqualTo(CancellationRegistry.CancelState.NOT_CANCELLED);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThat(this.cancellations.cancelState(RUN_ID)).as("他人发起的取消不得落到本轮的旗标上")
				.isEqualTo(CancellationRegistry.CancelState.NOT_CANCELLED);
			RunSnapshot owner = this.store.get(RUN_ID);
			assertThat(owner).as("A 的快照必须仍然存在").isNotNull();
			assertThat(owner.getStatus()).as("B 的取消不得改 A 的快照").isEqualTo(RunSnapshot.RUNNING);
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			assertThat(this.store.get(RUN_ID)).as("B 不能以知道的 cid+runId 读到 A 的记录").isNull();
		}
	}

	@Test
	void ownerStillCancelsOwnRunAfterForeignAttemptAndTheOtherRunStaysUntouched() {
		seedRun(TENANT_A, USER_A, SESSION_A, RUN_ID);
		seedRun(TENANT_B, USER_B, SESSION_B, RUN_B);

		ResponseEntity<?> foreign;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			foreign = controller().cancel(RUN_ID);
		}
		assertThat(foreign.getStatusCode().value()).as("B 知道 A 的 cid+runId 也必须被拒绝").isEqualTo(404);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThat(this.cancellations.cancelState(RUN_ID)).as("拒绝不得触碰 A 的取消旗标")
				.isEqualTo(CancellationRegistry.CancelState.NOT_CANCELLED);
		}

		ResponseEntity<?> own;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			own = controller().cancel(RUN_ID);
		}

		assertThat(own.getStatusCode().value()).as("记录身份本人仍可取消自己的轮次").isEqualTo(200);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThat(this.cancellations.cancelState(RUN_ID)).as("A 自己的取消必须可见")
				.isEqualTo(CancellationRegistry.CancelState.CANCELLED);
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			assertThat(this.cancellations.cancelState(RUN_B)).as("A 的取消不得波及 B 自己的轮次")
				.isEqualTo(CancellationRegistry.CancelState.NOT_CANCELLED);
			RunSnapshot snapshotB = this.store.get(RUN_B);
			assertThat(snapshotB).as("B 自己的快照必须仍然存在").isNotNull();
			assertThat(snapshotB.getStatus()).isEqualTo(RunSnapshot.RUNNING);
		}
	}

	private void seedRun(long tenantId, long userId, String sessionId, String runId) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
			this.store.create(runId, sessionId, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-cancel-shared", "取消请求",
					System.currentTimeMillis());
		}
	}

	private AiController controller() {
		return new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
				mock(ConfirmGate.class), this.store, mock(RunRegistry.class), this.cancellations,
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), this.properties,
				mock(Environment.class), mock(JobWatchdog.class));
	}

	private static <T> ObjectProvider<T> provider() {
		@SuppressWarnings("unchecked")
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		return provider;
	}

}
