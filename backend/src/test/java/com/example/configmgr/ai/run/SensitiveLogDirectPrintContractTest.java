package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.context.ContextSummaryClient;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/**
 * Task 1：直接打印敏感响应体/完整 Prompt 的失败契约。
 *
 * <p>只断言日志格式化消息（{@link ILoggingEvent#getFormattedMessage()}）不得直接出现 API key、
 * 私钥、用户 prompt、工具结果；异常对象/栈打印不在本契约断言面内。捕获 WARN/ERROR/INFO/DEBUG，
 * 覆盖流式上游错误、summary 4xx/5xx、summary 空 choices 与 turn_retry.reason。
 */
class SensitiveLogDirectPrintContractTest {

	private static final String API_KEY = "s" + "k-contract-1234567890abcdef1234567890";

	private static final String PRIVATE_KEY_BODY = "MIIECONTRACTKEYBODY0123456789";

	private static final String PRIVATE_KEY = "-----BEGIN RSA " + "PRIVATE KEY-----\n" + PRIVATE_KEY_BODY
			+ "\n-----END RSA " + "PRIVATE KEY-----";

	private static final String USER_PROMPT = "USER-PROMPT-SECRET-契约";

	private static final String TOOL_RESULT = "TOOL-RESULT-SECRET-契约";

	private static final String SYSTEM_PROMPT = "SUMMARY-SYSTEM-RULES-SECRET-契约";

	private static final String SUMMARY_MODEL_ID = "summary-contract-model";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime", null, null, this.chatModel,
			mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		AiTrace.clear();
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		when(this.providerRegistry.target(any(), eq("test-model"))).thenReturn(java.util.Optional.of(
				new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
						new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(null, "test-provider",
								"http://localhost", "/chat/completions", "test-model", "", "fp", false),
						"test-model", false)));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
				.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "direct-print-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService,
				this.properties, this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.transcript.append(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), anyInt()))
				.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		org.springframework.test.util.ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.cancellations.cancelState(anyString()))
				.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		AiTrace.clear();
		this.identity.close();
	}

	@Test
	void streamingUpstreamErrorNeverDirectlyPrintsResponseBodyPromptToolResultOrCredentials() {
		this.properties.getResilience().setMaxAttempts(2);
		try (LogCapture logs = new LogCapture()) {
			String runRetry = "run-direct-print-retry";
			String sessionRetry = "s-direct-print-retry";
			String credentialBody = "{\"error\":{\"message\":\"" + USER_PROMPT + " | " + TOOL_RESULT + " | "
					+ API_KEY + " | " + PRIVATE_KEY + "\"}}";
			when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(httpBody(500, credentialBody)));
			seedRun(runRetry, sessionRetry);
			List<Map<String, Object>> retryFrames = runTurn(runRetry, sessionRetry);
			assertThat(FrameContract.oneOfType(retryFrames, "error")).containsEntry("code",
					ErrorCodes.UPSTREAM_UNAVAILABLE);

			String runReject = "run-direct-print-reject";
			String sessionReject = "s-direct-print-reject";
			String promptAndToolBody = "{\"error\":{\"message\":\"" + USER_PROMPT + " | " + TOOL_RESULT + "\"}}";
			when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(httpBody(401, promptAndToolBody)));
			seedRun(runReject, sessionReject);
			List<Map<String, Object>> rejectFrames = runTurn(runReject, sessionReject);
			assertThat(FrameContract.oneOfType(rejectFrames, "error")).containsEntry("code",
					ErrorCodes.UPSTREAM_AUTH_FAILED);

			List<String> messages = logs.messages();
			assertNoSensitive(messages);
			assertThat(messages).noneMatch(message -> message.contains("sensitive body redacted"));
			assertThat(messages).anySatisfy(message -> assertThat(message)
					.contains("event=turn_retry").contains("runId=" + runRetry)
					.contains("code=UPSTREAM_UNAVAILABLE")
					.contains("reason=upstream returned HTTP 500 emitted="));
			assertThat(messages).anySatisfy(message -> assertThat(message)
					.contains("AI turn failed").contains("runId=" + runRetry)
					.contains("code=UPSTREAM_UNAVAILABLE").contains("upstream returned HTTP 500"));
			assertThat(messages).anySatisfy(message -> assertThat(message)
					.contains("AI turn failed").contains("runId=" + runReject)
					.contains("code=UPSTREAM_AUTH_FAILED").contains("upstream returned HTTP 401"));
		}
	}

	@Test
	void streamingNonHttpErrorMessageIsReplacedByExceptionClassName() {
		this.properties.getResilience().setMaxAttempts(1);
		String runId = "run-direct-print-nonhttp";
		String sensitiveMessage = USER_PROMPT + " " + TOOL_RESULT + " " + API_KEY + " " + PRIVATE_KEY;
		when(this.chatModel.stream(any(Prompt.class)))
				.thenReturn(Flux.error(new IllegalStateException(sensitiveMessage)));
		try (LogCapture logs = new LogCapture()) {
			seedRun(runId, "s-direct-print-nonhttp");
			List<Map<String, Object>> frames = runTurn(runId, "s-direct-print-nonhttp");
			assertThat(FrameContract.oneOfType(frames, "error")).containsEntry("code",
					ErrorCodes.UPSTREAM_STREAM_ERROR);

			List<String> messages = logs.messages();
			assertNoSensitive(messages);
			assertThat(messages).anySatisfy(message -> assertThat(message)
					.contains("AI turn failed").contains("runId=" + runId)
					.contains("code=UPSTREAM_STREAM_ERROR").contains("IllegalStateException"));
		}
	}

	@Test
	void summaryMissingChoicesFailsCodedWithoutDirectlyPrintingPrompt() {
		OpenAiApi api = mock(OpenAiApi.class);
		when(api.chatCompletionEntity(any(), any())).thenReturn(ResponseEntity.ok(
				new OpenAiApi.ChatCompletion("cmpl-summary", null, 1L, SUMMARY_MODEL_ID, null, null,
						"chat.completion", null)));
		when(api.chatCompletionStream(any(), any())).thenReturn(Flux.just(
				new OpenAiApi.ChatCompletionChunk("cmpl-summary", List.of(), 1L, SUMMARY_MODEL_ID, null, null,
						"chat.completion.chunk", null)));
		OpenAiChatModel model = summaryModel(api);
		ProviderRuntime summaryRuntime = summaryRuntime(model);
		ContextSummaryClient client = ContextSummaryClient.production(this.properties);
		try (LogCapture logs = new LogCapture()) {
			assertThatThrownBy(() -> client.summarize(SYSTEM_PROMPT, sensitiveTranscript(), summaryRuntime))
					.isInstanceOfSatisfying(CodedIllegalStateException.class,
							ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));
			assertNoSensitive(logs.messages());
		}
		finally {
			client.close();
		}
	}

	@Test
	void summaryHttp4xxAnd5xxDoNotDirectlyPrintPromptOrResponseBody() {
		for (int status : new int[] { 401, 503 }) {
			String sensitiveBody = "{\"error\":{\"message\":\"" + USER_PROMPT + " | " + TOOL_RESULT + " | "
					+ API_KEY + " | " + PRIVATE_KEY + "\"}}";
			// RED 对照脚手架：旧 ChatModel.call 走 RestClient，此处在修复前可捕获
			// DefaultRestClient 直接打印完整 prompt/请求体的 DEBUG 日志；当前流式路径走下方
			// WebClient exchangeFunction，不再经过此 RestClient mock。
			RestClient.Builder restBuilder = RestClient.builder();
			MockRestServiceServer server = MockRestServiceServer.bindTo(restBuilder).build();
			server.expect(requestTo("http://localhost:1/v1/chat/completions"))
					.andRespond(withStatus(HttpStatus.valueOf(status))
							.contentType(MediaType.APPLICATION_JSON).body(sensitiveBody));
			WebClient.Builder webBuilder = WebClient.builder().exchangeFunction(request -> Mono.just(
					ClientResponse.create(HttpStatus.valueOf(status))
							.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
							.body(sensitiveBody).build()));
			OpenAiApi api = new OpenAiApi("http://localhost:1", new SimpleApiKey("test-key"),
					new org.springframework.util.LinkedMultiValueMap<>(), "/v1/chat/completions", "/v1/embeddings",
					restBuilder, webBuilder, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER);
			OpenAiChatModel model = summaryModel(api);
			ProviderRuntime summaryRuntime = summaryRuntime(model);
			ContextSummaryClient client = ContextSummaryClient.production(this.properties);
			try (LogCapture logs = new LogCapture()) {
				assertThatThrownBy(() -> client.summarize(SYSTEM_PROMPT, sensitiveTranscript(), summaryRuntime))
						.isInstanceOfSatisfying(WebClientResponseException.class,
								ex -> assertThat(ex.getStatusCode().value()).isEqualTo(status));
				assertNoSensitive(logs.messages());
			}
			finally {
				client.close();
			}
		}
	}

	private static String sensitiveTranscript() {
		return "=== TRANSCRIPT ===\nuser: " + USER_PROMPT + "\ntool: " + TOOL_RESULT + "\nkey: " + API_KEY
				+ "\n" + PRIVATE_KEY;
	}

	private static OpenAiChatModel summaryModel(OpenAiApi api) {
		return new OpenAiChatModel(api, OpenAiChatOptions.builder().model(SUMMARY_MODEL_ID).build(),
				mock(ToolCallingManager.class), RetryTemplate.builder().maxAttempts(1).build(),
				ObservationRegistry.NOOP);
	}

	private static ProviderRuntime summaryRuntime(OpenAiChatModel model) {
		return new ProviderRuntime(7L, "summary-provider", SUMMARY_MODEL_ID, "http://localhost:1",
				"/v1/chat/completions", "summary|key",
				OpenAiChatOptions.builder().model(SUMMARY_MODEL_ID).build(), null, model, mock(ChatClient.class));
	}

	private static void assertNoSensitive(List<String> messages) {
		assertThat(messages).allSatisfy(message -> assertThat(message).doesNotContain(API_KEY)
				.doesNotContain(PRIVATE_KEY_BODY)
				.doesNotContain("BEGIN RSA PRIVATE KEY")
				.doesNotContain(USER_PROMPT)
				.doesNotContain(TOOL_RESULT)
				.doesNotContain(SYSTEM_PROMPT));
	}

	private List<Map<String, Object>> runTurn(String runId, String sessionId) {
		this.store.seedArchive(runId, FrameContract.fixture("start", 1L, "runId", runId, "sessionId", sessionId));
		SseChatEmitter out = this.registry.of(runId);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(runId, sessionId, AiContext.empty(), List.of(new org.springframework.ai.chat.messages.UserMessage("你好")), out);
		return clientView(runId, wire);
	}

	private void seedRun(String runId, String sessionId) {
		RunSnapshot snapshot = this.store.seedRun(runId, sessionId);
		snapshot.setModelId("test-model");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	private List<Map<String, Object>> clientView(String runId, FrameWire wire) {
		Map<Long, Map<String, Object>> bySeq = new java.util.LinkedHashMap<>();
		for (Map<String, Object> frame : FrameWire.normalize(this.store.events(runId))) {
			bySeq.putIfAbsent(((Number) frame.get("seq")).longValue(), frame);
		}
		for (Map<String, Object> frame : wire.frames()) {
			if (frame.get("seq") instanceof Number number) {
				bySeq.putIfAbsent(number.longValue(), frame);
			}
		}
		List<Map<String, Object>> all = new ArrayList<>(bySeq.values());
		all.sort(java.util.Comparator.comparingLong(frame -> ((Number) frame.get("seq")).longValue()));
		return all;
	}

	private static WebClientResponseException httpBody(int status, String body) {
		return WebClientResponseException.create(status, "status-" + status, HttpHeaders.EMPTY,
				body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
	}

	private static ChatResponse chunk(String text, String finishReason) {
		ChatGenerationMetadata metadata = finishReason == null ? ChatGenerationMetadata.NULL
				: ChatGenerationMetadata.builder().finishReason(finishReason).build();
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build(), metadata)));
	}

	private static final class LogCapture implements AutoCloseable {

		private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

		private final List<Logger> loggers = new ArrayList<>();

		private final List<Level> previousLevels = new ArrayList<>();

		private LogCapture() {
			this.appender.start();
			attach("com.example.configmgr.ai");
			attach("org.springframework.ai");
			attach("org.springframework.web");
		}

		private void attach(String name) {
			Logger logger = (Logger) LoggerFactory.getLogger(name);
			this.loggers.add(logger);
			this.previousLevels.add(logger.getLevel());
			logger.setLevel(Level.DEBUG);
			logger.addAppender(this.appender);
		}

		private List<String> messages() {
			return this.appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
		}

		@Override
		public void close() {
			for (int index = 0; index < this.loggers.size(); index++) {
				Logger logger = this.loggers.get(index);
				logger.detachAppender(this.appender);
				logger.setLevel(this.previousLevels.get(index));
			}
			this.appender.stop();
		}

	}

}
