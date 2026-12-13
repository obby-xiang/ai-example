package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>非法 schema 的表单不得先变成一张"已拒绝"卡，再让下一张可用卡跟在后面</b>。
 *
 * <h2>被钉住的缺陷（浏览器实测）</h2>
 * 模型给的 {@code generative_form} 顶层 {@code purpose}/{@code scenario}/{@code title} 不合法时，
 * 后端<b>确实</b>没挂起、没下发 {@code frontend_tool_request}，但执行循环仍为它补了
 * {@code tool_start} + {@code frontend_tool_result(outcome=failed)} —— 用户屏幕上先落一张"已拒绝"的表单卡，
 * 模型纠正后重出一张合法表单，再落第二张卡。用户看到的是"一张坏的 + 一张好的"，而实际只有一次收集意图。
 *
 * <h2>本批口径</h2>
 * 生成式表单的 schema / 槽位<b>系统拒绝</b>（{@code FORM_SCHEMA_REJECTED} /
 * {@code FORM_SLOTS_ALREADY_KNOWN}）只回执模型：<b>一条会产生卡片的帧都不发</b>
 * （{@code tool_start} / {@code frontend_tool_request} / {@code frontend_tool_result} /
 * {@code suspended} / {@code confirm_request} 全无），条目、日志与模型回执照旧。
 * 选择卡由宿主确定性下发，模型把 schema 改对也不会让卡片出现；用户取消/拒绝<b>宿主</b>表单的既有语义不变
 * （不在本用例的判据内：它走的是回灌闸门，不经过入参闸门）。
 */
class GenerativeFormSchemaRejectSilenceTest {

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.BeforeEach
	void bindIdentity() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private static final String SESSION_ID = "s-form-schema-silence";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "form-schema-silence");

	private static final String ILLEGAL_CALL_ID = "call-form-illegal";

	private static final String LEGAL_CALL_ID = "call-form-legal";

	/** 三层顶层属性同时不合法：{@code scenario} 越白名单、{@code purpose} 越白名单、{@code title} 非文本。 */
	private static final String ILLEGAL_ARGS = "{\"form\":{\"scenario\":\"REPORT\",\"purpose\":\"COLLECT_HOLIDAY\","
			+ "\"title\":7,\"fields\":[{\"key\":\"keyword\",\"label\":\"关键字\",\"type\":\"text\"}]}}";

	/** 合法选择表单：schema 过白名单，但模型调用仍被槽位规则拒绝（选择卡只由宿主下发）。 */
	private static final String LEGAL_ARGS = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
			+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}";

	/** 会产生用户卡片的帧型（本批要求非法 schema 一条都不发）。 */
	private static final Set<String> CARD_FRAME_TYPES = Set.of("suspended", "tool_start", "frontend_tool_request",
			"frontend_tool_result", "confirm_request");

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final AiProperties properties = new AiProperties();

	/** 生产形态的复核器（真实白名单规则），不是桩：被钉住的正是"真 schema 被拒后的帧面"。 */
	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		// 生产形态：park=true（帧前移/挂起与前移的先后顺序都按生产走）
		this.properties.getPark().setEnabled(true);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf("generative_form")).thenReturn(ToolMeta.Channel.FRONTEND);
		when(this.toolRegistry.riskOf("generative_form")).thenReturn(ToolMeta.RiskLevel.WRITE);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@Test
	void illegalAndModelIssuedFormsEmitNoCardFrame() {
		// ===== 第一轮：非法顶层 purpose/scenario/title ⇒ 系统拒绝只回执模型 =====
		ToolExecutionResult rejected = manager().executeToolCalls(prompt(), response(ILLEGAL_CALL_ID, ILLEGAL_ARGS));

		assertThat(this.store.archivedTypes(RUN_ID))
			.as("非法 schema 不得在界面上留下任何卡片帧（否则用户先看到一张'已拒绝'卡）")
			.doesNotContainAnyElementsOf(CARD_FRAME_TYPES);
		assertThat(framesText())
			.as("被拒的那次调用连 id 都不该出现在任何一帧里")
			.doesNotContain(ILLEGAL_CALL_ID);

		// 模型仍收到纠正回执：码 + 逐条"改哪一处"（purpose / scenario / title 三处都在）
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolResponseData(rejected));
		assertThat(envelope.outcome()).isEqualTo("rejected");
		assertThat(envelope.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
		assertThat(envelope.message()).contains(GenerativeFormRules.SCHEMA_REJECTED)
			.contains("未向前端下发表单")
			.contains("purpose")
			.contains("scenario")
			.contains("title");
		// 条目留在账上（审计/排障面），但不进 PENDING
		assertThat(this.store.pending(RUN_ID, ILLEGAL_CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(this.store.pending(RUN_ID, ILLEGAL_CALL_ID).getCode())
			.isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);

		// ===== 第二轮：schema 改对了，但模型仍不得下发选择卡（槽位规则拒绝） =====
		ToolExecutionResult slotRejected = manager().executeToolCalls(
				prompt(), response(LEGAL_CALL_ID, LEGAL_ARGS));

		ToolResultEnvelope slotEnvelope = ToolResultEnvelope.fromJson(toolResponseData(slotRejected));
		assertThat(slotEnvelope.outcome()).isEqualTo("rejected");
		assertThat(slotEnvelope.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(slotEnvelope.message()).contains("未向前端下发表单").contains("宿主选择卡");

		assertThat(this.store.archivedTypes(RUN_ID))
			.as("模型下发的选择表单同样不得产生卡片帧")
			.doesNotContainAnyElementsOf(CARD_FRAME_TYPES);
		assertThat(framesText()).as("两次调用在帧面都没有留痕")
			.doesNotContain(ILLEGAL_CALL_ID)
			.doesNotContain(LEGAL_CALL_ID);
		assertThat(this.store.pending(RUN_ID, LEGAL_CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(this.store.pending(RUN_ID, LEGAL_CALL_ID).getCode())
			.isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private SpToolCallingManager manager() {
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), provider, Runnable::run, null, ToolExecutionExecutors.retryScheduler());
		return SpToolCallingManagerTestFactory.create(this.store, this.registry, gate, this.toolRegistry,
				mock(MessageJsonCodec.class), this.beacon, this.cancellations,
				new ToolResultLimiter(this.properties), List.of((FrontendToolGuard) this.guard),
				null, null, null, null, this.properties, ToolExecutionExecutors.identityPropagating());
	}

	/** 归档帧的整体文本（判"某次调用是否在任何一帧里留痕"）。 */
	private String framesText() {
		return this.store.events(RUN_ID).toString();
	}

	private static String toolResponseData(ToolExecutionResult result) {
		return result.conversationHistory()
			.stream()
			.filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
			.map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
			.flatMap(message -> message.getResponses().stream())
			.map(org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse::responseData)
			.findFirst()
			.orElseThrow(() -> new AssertionError("模型没有收到工具回执"));
	}

	private static Prompt prompt() {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(List.of())
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("出一张表单")), options);
	}

	private static ChatResponse response(String toolCallId, String arguments) {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(toolCallId, "function", "generative_form", arguments)))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

}
