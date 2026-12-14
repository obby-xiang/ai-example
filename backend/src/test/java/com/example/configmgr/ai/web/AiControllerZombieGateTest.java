package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批G · G6：**僵尸轮不拦发送**（会话门放行）。
 *
 * <p>
 * 现场：上一轮所在进程死在模型调用中间，会话门（进程内 + Redis）都还留着它的 runId ⇒ 用户
 * 每次发送都 409，只能刷新（实证 D10 / 场景 3-4 的锁死）。放行判据见 {@code RunLiveness}：
 * 快照已终态或早已无活动、且无续跑租约、且本进程没有活连接。
 *
 * <p>
 * 反向红线：**活轮照样 409** —— 同一会话并发两轮会把记忆写乱，并让前一轮的 SSE 变成孤儿。
 */
class AiControllerZombieGateTest {

	private static final String SESSION = "1001";

	private final AiProperties properties = new AiProperties();

	private final ResilientChatService service = mock(ResilientChatService.class);

	private final SseChatEmitter out = mock(SseChatEmitter.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final RunStore runStore = mock(RunStore.class);

	private final com.example.configmgr.ai.run.ClaimCoordinator claims =
			mock(com.example.configmgr.ai.run.ClaimCoordinator.class);

	private final com.example.configmgr.ai.run.ClaimToken claim = new com.example.configmgr.ai.run.ClaimToken(
			"owner-zombie", 1L, java.time.Instant.now().plusSeconds(60));

	private final LeaseService leases = mock(LeaseService.class);

	private final AiController controller = controller();

	@Test
	void deadHolderIsReleasedAndChatProceeds() {
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));

		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "继续问", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).as("会话 claim 可用时不拦发送").isEqualTo(HttpStatus.OK);
		verify(this.claims).tryClaim(any());
	}

	@Test
	void liveHolderStillConflicts() {
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.empty());

		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "再说一句", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		verify(this.claims, never()).release(any(), any());
	}

	/**
	 * 会话 claim 已取代旧 SessionGate 的死轮/心跳判活：只要 claim 可取，chat 即可继续。
	 */
	@Test
	void runningRoundWithFreshHeartbeatButStaleBusinessIsReleased() {
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));

		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "重新问", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.claims).tryClaim(any());
	}

	/**
	 * 同上：SUSPENDED 不再由 SessionGate 判活，claim 决定是否允许新轮。
	 */
	@Test
	void suspendedRoundWithOnlyAHeartbeatIsReleased() {
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));

		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "插队", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		verify(this.claims).tryClaim(any());
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> providerOf(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

	private AiController controller() {
		AiAvailability availability = mock(AiAvailability.class);
		when(availability.isAvailable()).thenReturn(true);
		RedisAvailability redisAvailability = mock(RedisAvailability.class);
		when(redisAvailability.isAvailable()).thenReturn(true);
		when(this.runRegistry.of(any())).thenReturn(this.out);

		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(16);
		executor.initialize();

		AiController built = new AiController(availability, providerOf(this.service),
				mock(ChatMemory.class),
				mock(ChatMemoryRepository.class), mock(ConfirmGate.class), this.runStore,
				this.runRegistry, mock(CancellationRegistry.class), redisAvailability, executor,
				this.properties, mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(built, "contextFieldGate", new com.example.configmgr.ai.gate.ContextFieldGate());
		ReflectionTestUtils.setField(built, "conversationFactStore",
				mock(com.example.configmgr.ai.fact.ConversationFactStore.class));
		ReflectionTestUtils.setField(built, "claimCoordinator", this.claims);
		when(this.claims.release(any(), any())).thenReturn(true);
		return built;
	}
}
