package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P1-1：{@code GET /api/ai/events/{runId}} 在<b>快照读失败</b>时必须 503（{@code AI_REDIS_UNAVAILABLE}），不是 500。
 *
 * <p>这条用例走的是<b>真实 {@link RunStore}</b>：Redis 客户端换成一个"读就抛
 * {@link RedisConnectionFailureException}"的桩（真实 Lettuce 断连就是这个类型），
 * {@code get} 的实现照常执行、异常分类照常发生 —— 而不是把 {@code RunStore#get} 本身 mock 成抛。
 *
 * <p>为什么选 {@code /events}：它是 {@code runStore.get(runId)} 的<b>第一跳</b>（`AiController#events`），
 * 前面没有会吞异常的探活；{@code /runs/current} 的第一跳是会话索引读（该读自带降级返回 null），
 * 覆盖到的不是同一条路径。两者共用同一个 {@code get}，分类修好后同时受益。
 */
class AiControllerEventsStateUnavailableTest {

	private static final String RUN_ID = "run-events-down";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private static final String ENGLISH_MESSAGE = "The AI service is temporarily unavailable. Please try again later.";

	private static final String CHINESE_MESSAGE = "AI 服务暂不可用，请稍后重试。";

	@Test
	void snapshotReadFailureReturns503InsteadOf500() throws Exception {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("boom"));
		RunStore store = new RunStore(redis, new AiProperties());

		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(SessionGate.class),
				mock(ConfirmGate.class), store, mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		GlobalExceptionHandler handler = new GlobalExceptionHandler(new ErrorBodyFactory(provider()));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).setControllerAdvice(handler).build();

		mvc.perform(get("/api/ai/events/" + RUN_ID))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value(ErrorCodes.AI_REDIS_UNAVAILABLE))
			.andExpect(jsonPath("$.message").value("AI 服务暂不可用，请稍后重试。"));
	}

	@Test
	void archiveTailFailureUsesEnglishRecordLanguageAgainstChineseRequest() throws Exception {
		assertArchiveTailFailureMessage(RequestContext.EN, RequestContext.ZH, ENGLISH_MESSAGE);
	}

	@Test
	void archiveTailFailureUsesChineseRecordLanguageAgainstEnglishRequest() throws Exception {
		assertArchiveTailFailureMessage(RequestContext.ZH, RequestContext.EN, CHINESE_MESSAGE);
	}

	private void assertArchiveTailFailureMessage(String recordLanguage, String requestLanguage, String expectedMessage)
			throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId("s-events-lang");
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setLanguage(recordLanguage);

		RunStore store = mock(RunStore.class);
		when(store.get(RUN_ID)).thenReturn(snapshot);
		FrameStore frameStore = mock(FrameStore.class);
		when(frameStore.lastSeqIfKnown(RUN_ID)).thenReturn(OptionalLong.empty());

		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(SessionGate.class),
				mock(ConfirmGate.class), store, mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "frameStore", frameStore);
		ReflectionTestUtils.setField(controller, "errorBodyFactory", errorBodyFactory());
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(TENANT_ID, USER_ID), requestLanguage)) {
			mvc.perform(get("/api/ai/events/{runId}", RUN_ID).accept(MediaType.TEXT_EVENT_STREAM))
				.andExpect(status().isServiceUnavailable())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
				.andExpect(jsonPath("$.code").value(ErrorCodes.AI_REDIS_UNAVAILABLE))
				.andExpect(jsonPath("$.message").value(expectedMessage))
				.andExpect(jsonPath("$.degraded").value(true));
		}
	}

	private static ErrorBodyFactory errorBodyFactory() {
		ResourceBundleMessageSource source = new ResourceBundleMessageSource();
		source.setBasename("messages");
		source.setDefaultEncoding(StandardCharsets.UTF_8.name());
		source.setFallbackToSystemLocale(false);
		DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
		beans.registerSingleton(MessageSource.class.getName(), source);
		return new ErrorBodyFactory(beans.getBeanProvider(MessageSource.class));
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
