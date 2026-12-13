package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>启动扫描也必须过会话门</b>（续跑/启动/死卡三条入口同一口径的第 2 条）。
 *
 * <p>{@link StartupResumeRunner} 不自己取门：它把每一轮交给 {@link ResumeService}，由后者在
 * "写 RUNNING / 交棒"<b>之前</b> acquire。本用例锁的是这个漏斗真的成立 —— 会话被另一轮占着时，
 * 启动扫描必须报 {@code SESSION_BUSY}、快照一字节不动、驱动执行器零调用，且不得把别人的门释放掉。
 */
class StartupResumeRunnerSessionGateTest {

	private static final String SESSION_ID = "s-startup-gate";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "startup-gate");

	private static final String OTHER_RUN = "run-startup-other";

	/** 语料带归属：启动扫描只推进带身份的轮次（无身份 legacy 轮一律跳过，见 LEGACY_NO_IDENTITY）。 */
	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private final Map<String, String> locks = new ConcurrentHashMap<>();

	private final AiProperties properties = new AiProperties();

	private final SessionGate gate = gate();

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final ResumeTestFixture fixture = new ResumeTestFixture();

	private final ResilientChatService chatService = this.fixture.chatService();

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final ResumeService service = new ResumeService(this.store, mock(RunRegistry.class), this.codec,
			this.chatService, mock(SpToolCallingManager.class), this.executor,
			this.properties, this.cancellations, this.limiter);

	private final AiAvailability availability = mock(AiAvailability.class);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		ReflectionTestUtils.setField(this.service, "sessionGate", this.gate);
		when(this.availability.isAvailable()).thenReturn(true);
		this.properties.getResume().setOnStartup(true);
		when(this.chatService.systemPromptText(any(AiContext.class),
				org.mockito.ArgumentMatchers.anyBoolean())).thenReturn("SYSTEM");
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void startupScanReportsSessionBusyWithoutTouchingTheSnapshot() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setModelId("test-model");
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.fixture.seedHistory(SESSION_ID, List.of(new UserMessage("继续")));
		this.store.save(snapshot);
		snapshot.setUpdatedAtMs(777L);
		// 会话门的键按身份分桶（TenantKeyScope）：语料带归属后，抢门的也必须在同一身份下抢
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
			assertThat(this.gate.acquire(SESSION_ID, OTHER_RUN)).isNull();
		}

		Map<String, Object> report = new StartupResumeRunner(this.service, this.store, this.properties,
				this.availability).scan(true);

		@SuppressWarnings("unchecked")
		List<Map<String, Object>> resumed = (List<Map<String, Object>>) report.get("resumed");
		assertThat(resumed).hasSize(1);
		assertThat(resumed.get(0)).containsEntry("outcome", "SESSION_BUSY");
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.getUpdatedAtMs()).as("SESSION_BUSY 不得写快照").isEqualTo(777L);
		verify(this.executor, never()).execute(any(Runnable.class));
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
			assertThat(this.gate.currentRunId(SESSION_ID)).as("不得误释放别的轮的门").isEqualTo(OTHER_RUN);
		}
	}

	@SuppressWarnings("unchecked")
	private SessionGate gate() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			synchronized (this.locks) {
				if (this.locks.containsKey(key)) {
					return false;
				}
				this.locks.put(key, invocation.getArgument(1));
				return true;
			}
		});
		when(values.get(anyString())).thenAnswer(invocation -> this.locks.get(invocation.getArgument(0)));
		doAnswer(invocation -> {
			synchronized (this.locks) {
				this.locks.put(invocation.getArgument(0), invocation.getArgument(1));
			}
			return null;
		}).when(values).set(anyString(), anyString(), any(Duration.class));
		when(redis.delete(anyString())).thenAnswer(invocation -> this.locks.remove(invocation.getArgument(0)) != null);
		when(redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation ->
			this.locks.containsKey(invocation.getArgument(0)));
		// 现行 SessionGate 的取门走单键 ACQUIRE Lua（redis.execute）：按脚本语义返回 1/0，
		// 不得返回 null（那会被生产按"取门结果不可知" fail-closed）。
		doAnswer(invocation -> {
			RedisScript<?> script = invocation.getArgument(0);
			String body = script.getScriptAsString();
			List<?> keys = invocation.getArgument(1);
			Object[] args = java.util.Arrays.copyOfRange(invocation.getArguments(), 2,
					invocation.getArguments().length);
			String key = String.valueOf(keys.getFirst());
			synchronized (this.locks) {
				String current = this.locks.get(key);
				if (body.contains("SESSION_LOCK_ACQUIRE")) {
					String value = String.valueOf(args[0]);
					String runId = String.valueOf(args[2]);
					if (current == null || current.equals(runId) || current.startsWith(runId + "|")) {
						this.locks.put(key, value);
						return 1L;
					}
					return 0L;
				}
				return 0L;
			}
		}).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
		return new SessionGate(redis, this.properties);
	}

}
