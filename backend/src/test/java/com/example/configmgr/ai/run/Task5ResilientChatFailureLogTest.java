package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Task5ResilientChatFailureLogTest {

	private static final String RUN_ID = "run-task5-failure-log";

	private static final String SESSION_ID = "s-task5-failure-log";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "model", "http://localhost",
		"/chat/completions", "k", null, null, this.chatModel, mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private RequestContextUtils.SafeCloseable identity;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "task5-failure-log-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
			this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
			this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
		AiConfigService.ChatTarget target = new AiConfigService.ChatTarget(
			new AiConfigService.ResolvedProvider(7L, "prov", "http://localhost", "/chat/completions",
				"model", "k", "fp", false),
			"model");
		when(this.providerRegistry.target(any(), anyString())).thenReturn(Optional.of(target));
		when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(), anyBoolean(), any()))
			.thenReturn(this.runtime);
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setProviderId(7L);
		snapshot.setModelId("model");
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("问题"))));
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void aiTurnFailureErrorLogCarriesStreamViolationThrowable() {
		Logger logger = (Logger) LoggerFactory.getLogger(ResilientChatService.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			when(this.chatModel.stream(any(Prompt.class)))
				.thenReturn(Flux.error(new IllegalStateException("task5 upstream boom")));

			SseChatEmitter out = this.registry.of(RUN_ID);
			FrameWire.attachTo(out);
			this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("问题")), out);

			ILoggingEvent error = appender.list.stream()
				.filter(event -> event.getLevel() == Level.ERROR)
				.filter(event -> event.getFormattedMessage().startsWith("AI turn failed"))
				.findFirst()
				.orElseThrow(() -> new AssertionError("缺少 AI turn failed ERROR 日志"));
			assertThat(error.getFormattedMessage()).contains("runId=" + RUN_ID).contains("sessionId=" + SESSION_ID);
			assertThat(error.getThrowableProxy()).isNotNull();
			assertThat(error.getThrowableProxy().getClassName()).isEqualTo(StreamViolationException.class.getName());
		}
		finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

}
