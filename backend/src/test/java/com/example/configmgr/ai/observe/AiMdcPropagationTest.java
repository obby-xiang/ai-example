package com.example.configmgr.ai.observe;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.ContextSummaryClient;
import com.example.configmgr.ai.context.SummaryRequest;
import com.example.configmgr.ai.context.SummaryResult;
import com.example.configmgr.ai.context.TestProviderRuntime;
import com.example.configmgr.ai.context.ToolSchemaSnapshot;
import com.example.configmgr.ai.exec.AiExecutorConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MDC 跨线程传递用例（AI 可观测性专项·日志链路追踪批）。
 *
 * <p>缺口来自两处真实边界，本类各用一条用例直证：
 * <ul>
 * <li>{@link AiMdcTaskDecorator} × {@code ThreadPoolTaskExecutor}（挂起池 / 续跑触发池）；</li>
 * <li>{@link ContextSummaryClient}：摘要请求跑在<b>有界平台线程池</b>里，MDC 同样不继承。</li>
 * </ul>
 */
class AiMdcPropagationTest {

	private static final String RUN_ID = "run-mdc-pool";

	private static final String SESSION_ID = "s-mdc-pool";

	@AfterEach
	void tearDown() {
		AiTrace.clear();
	}

	@Test
	void taskDecoratorCarriesTheAnchorIntoThePool() throws Exception {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
		executor.setCorePoolSize(1);
		executor.setMaxPoolSize(1);
		executor.setQueueCapacity(4);
		executor.setThreadNamePrefix("mdc-decorator-");
		executor.setTaskDecorator(new AiMdcTaskDecorator());
		executor.initialize();
		try {
			AiTrace.bind(RUN_ID, SESSION_ID);
			AtomicReference<String> runIdInPool = new AtomicReference<>();
			AtomicReference<String> sessionIdInPool = new AtomicReference<>();
			CountDownLatch done = new CountDownLatch(1);

			executor.execute(() -> {
				runIdInPool.set(MDC.get(AiTrace.RUN_ID));
				sessionIdInPool.set(MDC.get(AiTrace.SESSION_ID));
				done.countDown();
			});

			assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(runIdInPool.get()).as("池里跑的任务带上了提交时刻的 runId").isEqualTo(RUN_ID);
			assertThat(sessionIdInPool.get()).isEqualTo(SESSION_ID);
		}
		finally {
			executor.shutdown();
		}
	}

	@Test
	void productionSuspendPoolIsWiredWithTheDecorator() throws Exception {
		ThreadPoolTaskExecutor executor = new AiExecutorConfig().aiRunExecutor(new AiProperties());
		try {
			AiTrace.bind(RUN_ID, SESSION_ID);
			AtomicReference<String> runIdInPool = new AtomicReference<>();
			CountDownLatch done = new CountDownLatch(1);

			executor.execute(() -> {
				runIdInPool.set(MDC.get(AiTrace.RUN_ID));
				done.countDown();
			});

			assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(runIdInPool.get()).as("挂起池（aiRunExecutor）必须装 AiMdcTaskDecorator").isEqualTo(RUN_ID);
		}
		finally {
			executor.shutdown();
		}
	}

	@Test
	void summaryCallRunsWithTheCallerAnchor() throws Exception {
		AiProperties properties = new AiProperties();
		AtomicReference<String> runIdSeenBySummary = new AtomicReference<>();
		AtomicReference<String> sessionIdSeenBySummary = new AtomicReference<>();
		ChatModel model = mock(ChatModel.class);
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			runIdSeenBySummary.set(MDC.get(AiTrace.RUN_ID));
			sessionIdSeenBySummary.set(MDC.get(AiTrace.SESSION_ID));
			AssistantMessage output = new AssistantMessage(
					"目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E");
			return new ChatResponse(List.of(new Generation(output)),
					ChatResponseMetadata.builder().model("turn-model").build());
		});
		ThreadPoolTaskExecutor sharedExecutor = new AiExecutorConfig().aiRunExecutor(properties);
		ContextSummaryClient client = new ContextSummaryClient(properties, sharedExecutor);
		try {
			AiTrace.bind(RUN_ID, SESSION_ID);
			SummaryRequest request = new SummaryRequest("系统", ToolSchemaSnapshot.empty(), "业务",
					null, List.of("材料"), "五段摘要指令");

			SummaryResult result = client.summarize(request, TestProviderRuntime.runtime("turn-model", model));

			assertThat(result.content()).contains("目标与约束");
			assertThat(runIdSeenBySummary.get()).as("摘要共享执行器同样带着这一轮的锚点").isEqualTo(RUN_ID);
			assertThat(sessionIdSeenBySummary.get()).isEqualTo(SESSION_ID);
		}
		finally {
			client.close();
			sharedExecutor.shutdown();
		}
	}

}
