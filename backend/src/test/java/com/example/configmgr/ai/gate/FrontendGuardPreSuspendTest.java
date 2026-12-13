package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>前端工具入参闸门必须早于挂起公告</b>（GF6 / G-13 / X-10 的 E2E 回归位）。
 *
 * <h2>被钉住的缺陷</h2>
 * 设计契约（{@code SpToolCallingManager} 类注）是"复核器不通过 ⇒ <b>不挂起、不下发</b>"：
 * 前端既不该看到非法 schema 的卡，也不该收到 {@code frontend_tool_request}。
 * park 批把整批请求帧提前公布（{@code publishRequestsForParkedBatch}）之后，入参闸门仍在
 * {@code awaitFrontend} 里才执行 —— 于是非法 {@code generative_form} 依然先拿到
 * {@code suspended} + {@code frontend_tool_request}，随后才被判 {@code REJECTED_ARGUMENTS}。
 * E2E 取证（本次 CI 的 gfc-GF6.sse.txt）逐帧可见：suspended(2) → frontend_tool_request(3) →
 * tool_start(4) → frontend_tool_result(rejected)(5) —— "已下发"这件事发生在拒绝之前。
 *
 * <h2>本批口径</h2>
 * 前端通道条目的入参复核<b>前移到挂起前</b>（与确认门的 F5 预检同一位置）：不通过即结算
 * {@code REJECTED_ARGUMENTS} 并<b>排除出 suspended</b>，因此不会公告、不会下发。
 *
 * <p>浏览器实测批（{@code FORM_SCHEMA_REJECTED} 零卡片）：结局帧<b>也不再产出</b> ——
 * 生成式表单的系统拒绝只回执模型。此前执行循环仍补 {@code tool_start} + {@code frontend_tool_result}，
 * 用户屏幕上就先落一张"已拒绝"的表单卡，模型改对后再落一张可用卡（两张卡、一次收集意图）。
 * 模型照样拿到结构化拒绝并可以改值重试。
 */
class FrontendGuardPreSuspendTest {

	private static final String SESSION_ID = "s-fe-reject";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "fe-reject");

	private static final String CALL_ID = "call-form-rejected";

	private static final String REJECT_CODE = "FORM_SCHEMA_REJECTED";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final AiProperties properties = new AiProperties();

	private SpToolCallingManager manager;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.properties.getPark().setEnabled(true);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf("generative_form")).thenReturn(ToolMeta.Channel.FRONTEND);
		when(this.toolRegistry.riskOf("generative_form")).thenReturn(ToolMeta.RiskLevel.WRITE);
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), provider, Runnable::run, null, (ConfirmGate.RetryScheduler) null);
		this.manager = newManager(rejectingGuard());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private SpToolCallingManager newManager(FrontendToolGuard guard) {
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), provider, Runnable::run, null, (ConfirmGate.RetryScheduler) null);
		return SpToolCallingManagerTestFactory.create(this.store, this.registry, gate, this.toolRegistry,
				mock(MessageJsonCodec.class), this.beacon, this.cancellations,
				new ToolResultLimiter(this.properties), List.of(guard));
	}

	@Test
	void rejectedFrontendArgumentsNeverEnterTheSuspendedBatchOrReachTheFrontend() {
		ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

		assertThat(this.store.archivedTypes(RUN_ID))
			.as("非法入参不得公告挂起、不得下发请求帧（前端看不到这张卡）")
			.doesNotContain("suspended", "frontend_tool_request");
		assertThat(this.store.archivedTypes(RUN_ID))
			.as("schema 系统拒绝连结局帧也不发：用户面零卡片（模型回执不受影响）")
			.doesNotContain("tool_start", "frontend_tool_result", "confirm_request");
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getCode()).isEqualTo(REJECT_CODE);
		assertThat(this.store.get(RUN_ID).getStatus())
			.as("被拒的调用不进入挂起态")
			.isNotEqualTo(RunSnapshot.SUSPENDED);
		ToolResponseMessage toolMessage = result.conversationHistory()
			.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.findFirst()
			.orElseThrow();
		assertThat(toolMessage.getResponses()).hasSize(1);
		assertThat(toolMessage.getResponses().get(0).responseData())
			.as("模型收到的是工具结果（含拒绝码），不是「什么都没发生」")
			.contains(REJECT_CODE);
	}

	@Test
	void guardReceivesRunContextForSlotRelease() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setContext(AiContext.of("tasks", null, null, null,
				Map.of(TaskSlots.EXTRA_KEY, new TaskSlots(null, List.of("CURRENCY")).toMap())).toMap());
		this.store.save(snapshot);
		this.manager = newManager(slotAwareGuard());

		this.manager.executeToolCalls(prompt(), response());

		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus())
			.as("槽位放行依赖 run 上下文：manager 必须把 AiContext 传给复核器")
			.isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getCode()).isEqualTo("FORM_SLOTS_ALREADY_KNOWN");
	}

	private static FrontendToolGuard rejectingGuard() {
		return new FrontendToolGuard() {

			@Override
			public boolean isSupported(String toolName) {
				return "generative_form".equals(toolName);
			}

			@Override
			public Verdict inspectArguments(String argumentsJson) {
				return reject();
			}

			@Override
			public Verdict inspectArguments(String toolName, String argumentsJson) {
				return reject();
			}

			@Override
			public Verdict inspectResult(String argumentsJson, String resultJson) {
				return Verdict.accept();
			}

			private Verdict reject() {
				return Verdict.reject(REJECT_CODE, "表单 schema 未通过白名单校验",
						List.of("fields[4].type=html 不在白名单类型内"));
			}
		};
	}

	/**
	 * 只在<b>三参重载</b>里看上下文的复核器：两参版本放行 ⇒ 若 manager 仍调旧重载，本用例会红。
	 */
	private static FrontendToolGuard slotAwareGuard() {
		return new FrontendToolGuard() {

			@Override
			public boolean isSupported(String toolName) {
				return "generative_form".equals(toolName);
			}

			@Override
			public Verdict inspectArguments(String argumentsJson) {
				return Verdict.accept();
			}

			@Override
			public Verdict inspectArguments(String toolName, String argumentsJson, AiContext context) {
				TaskSlots slots = TaskSlots.fromExtra(context == null ? null : context.getExtra());
				return slots.hasDefCodes()
						? Verdict.reject("FORM_SLOTS_ALREADY_KNOWN", "配置项已确定", List.of("已确定配置项"))
						: Verdict.accept();
			}

			@Override
			public Verdict inspectResult(String argumentsJson, String resultJson) {
				return Verdict.accept();
			}
		};
	}

	private static Prompt prompt() {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(List.of())
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("出一张筛选表单")), options);
	}

	private static ChatResponse response() {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "generative_form",
					"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,\"options\":[{\"value\":\"A\"}]}]}}")))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

}
