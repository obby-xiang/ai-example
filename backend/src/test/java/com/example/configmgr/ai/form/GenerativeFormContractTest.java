package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 配置项选择表单的契约对账：工具名、生成的 JSON Schema、白名单属性、守卫认领与槽位拒绝。
 *
 * <p>三份描述必须一致：{@code @Tool(name=…)} 的工具名 == {@link GenerativeFormRules#TOOL_NAME}；
 * {@code AiTools} 的 record 属性名 == 规则白名单；守卫只认领自己的工具。
 *
 * <p>选择卡由宿主确定性下发，模型调用一律被槽位规则拒绝（不向前端下发表单）。
 */
class GenerativeFormContractTest {

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	/** 服务依赖传 null：本类只读方法签名（生成 Schema），不调用任何工具方法体。 */
	private final AiTools aiTools = new AiTools(null, null, null);

	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	private static final String VALID_ARGS = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
			+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"},{\"value\":\"DOC_TYPE\",\"label\":\"单据类型\"}]}]}}";

	private static final String VALID_RESULT = "{\"defCodes\":[\"CURRENCY\"],\"definitionDisplaySnapshot\":["
			+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true},"
			+ "{\"code\":\"DOC_TYPE\",\"name\":\"单据类型\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}]}";

	@Test
	void toolNameConstantMatchesTheRegisteredTool() {
		assertThat(callback().getToolDefinition().name()).isEqualTo(GenerativeFormRules.TOOL_NAME);
	}

	@Test
	void guardClaimsOnlyItsOwnTool() {
		assertThat(this.guard.canSupport(GenerativeFormRules.TOOL_NAME)).isTrue();
		assertThat(this.guard.canSupport("navigate_to")).isFalse();
		assertThat(this.guard.canSupport("unknown_tool")).isFalse();
		assertThat(this.guard.canSupport(null)).isFalse();
	}

	@Test
	void generatedSchemaIsTheSelectionMirror() throws Exception {
		JsonNode root = this.mapper.readTree(callback().getToolDefinition().inputSchema());

		// 顶层：只有 form 一个参数
		assertThat(fieldNames(root.path("properties"))).containsExactly("form");
		assertThat(textValues(root.path("required"))).containsExactly("form");
		assertThat(root.path("additionalProperties").asBoolean()).isFalse();

		// 表单级属性 == 白名单；通用表单字段（scenario 等）不再出现
		JsonNode form = root.path("properties").path("form");
		assertThat(fieldNames(form.path("properties")))
			.containsExactlyInAnyOrderElementsOf(GenerativeFormRules.FORM_ATTRIBUTES);
		assertThat(form.path("properties").has("scenario")).isFalse();
		assertThat(textValues(form.path("required"))).containsExactlyInAnyOrder("purpose", "fields");
		assertThat(form.path("properties").path("purpose").path("description").asText())
			.contains(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);

		// 字段级属性 == 白名单
		JsonNode field = form.path("properties").path("fields").path("items");
		assertThat(fieldNames(field.path("properties")))
			.containsExactlyInAnyOrderElementsOf(GenerativeFormRules.FIELD_ATTRIBUTES);
		assertThat(textValues(field.path("required")))
			.containsExactlyInAnyOrder("key", "label", "type", "required", "options");
		assertThat(field.path("properties").path("key").path("description").asText())
			.contains(GenerativeFormRules.DEF_CODES_KEY);
		assertThat(field.path("properties").path("type").path("description").asText())
			.contains("multi_select");
		JsonNode defaultValue = field.path("properties").path("defaultValue");
		assertThat(defaultValue.path("type").asText()).isEqualTo("array");
		assertThat(defaultValue.path("items").path("type").asText()).isEqualTo("string");

		// 选项级属性 == 白名单（FormOption 被引用两次，会被提升到 $defs）
		JsonNode option = deref(root, field.path("properties").path("options").path("items"));
		assertThat(fieldNames(option.path("properties")))
			.containsExactlyInAnyOrderElementsOf(GenerativeFormRules.OPTION_ATTRIBUTES);
		assertThat(textValues(option.path("required"))).containsExactly("value");
	}

	@Test
	void guardRejectsRemovedAssignReviewerPurposeWithoutLegacyHostHint() {
		String args = "{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\","
				+ "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
				+ "\"required\":true,\"options\":[{\"value\":\"102\",\"label\":\"复核人02\"}]}]}}";
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args, context(List.of()));

		assertRejected(verdict, GenerativeFormRules.SCHEMA_REJECTED);
		assertThat(verdict.render()).contains("purpose", GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS)
				.doesNotContain("仅宿主复核表单", "ASSIGN_REVIEWER 仅宿主");
	}

	@Test
	void guardRejectsArgumentsThatAreNotJson() {
		assertRejected(this.guard.inspectArguments("{不是 JSON"), GenerativeFormRules.SCHEMA_REJECTED);
		assertRejected(this.guard.inspectArguments(null), GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void guardRejectsModelIssuedSelectionFormAndPointsAtTheHostCard() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				VALID_ARGS, context(List.of()));

		assertRejected(verdict, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(verdict.render()).startsWith("FORM_SLOTS_ALREADY_KNOWN：当前不是可由模型重开选择卡的步骤或选择尚未初始化，本次未下发；由宿主现有流程继续。");
	}

	@Test
	void guardFailsClosedWhenTaskSlotsAreUnavailable() {
		Map<String, Object> slots = new LinkedHashMap<>();
		slots.put("taskType", "EXPORT");
		slots.put("unavailable", true);
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				VALID_ARGS, context(slots));

		assertRejected(verdict, ErrorCodes.AI_CONTEXT_UNAVAILABLE);
		assertThat(verdict.render()).startsWith("AI_CONTEXT_UNAVAILABLE：当前完整配置目录不可确认，本次未下发；恢复目录读取后再试，不生成不完整选项。");
	}

	@Test
	void guardRejectsInvalidSchemaBeforeSlotRules() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}", context(List.of()));

		assertRejected(verdict, GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void providedOptionValuesTreatsEmptyFieldsAsNoOptions() throws Exception {
		Method method = GenerativeFormGuard.class.getDeclaredMethod("providedOptionValues", JsonNode.class);
		method.setAccessible(true);
		@SuppressWarnings("unchecked")
		Set<String> values = (Set<String>) method.invoke(this.guard,
				this.mapper.readTree("{\"form\":{\"fields\":[]}}"));
		@SuppressWarnings("unchecked")
		Set<String> nonArray = (Set<String>) method.invoke(this.guard,
				this.mapper.readTree("{\"form\":{\"fields\":{}}}"));

		assertThat(values).isEmpty();
		assertThat(nonArray).isEmpty();
	}

	@Test
	void guardAcceptsValuesThatMatchTheSchema() {
		assertThat(this.guard.inspectResult(VALID_ARGS, VALID_RESULT).accepted()).isTrue();
	}

	/**
	 * 回灌必须是"值 JSON 对象"：前端把说明文字当结果回灌会被判
	 * {@code FORM_RESULT_REJECTED}（挂起不消费）。表单能力不可用时带 {@code cancelled=true}，
	 * 而不是回灌一段说明文字。
	 */
	@Test
	void guardRejectsFreeTextResultAndTellsTheFrontendWhatToDo() {
		assertRejected(this.guard.inspectResult(VALID_ARGS, "该工具前端不可用：无表单渲染器"),
				GenerativeFormRules.RESULT_REJECTED);
		assertRejected(this.guard.inspectResult(VALID_ARGS, "{\"other\":1}"),
				GenerativeFormRules.RESULT_REJECTED);
	}

	@Test
	void guardRejectsSelectionWithoutDisplaySnapshot() {
		assertRejected(this.guard.inspectResult(VALID_ARGS, "{\"defCodes\":[\"CURRENCY\"]}"),
				GenerativeFormRules.RESULT_REJECTED);
	}

	private static AiContext context(List<String> defCodes) {
		TaskSlots slots = new TaskSlots(null, defCodes);
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
		return AiContext.of("tasks", null, null, 42L, extra);
	}

	private static AiContext context(Map<String, Object> slots) {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, slots);
		return AiContext.of("tasks", null, null, 42L, extra);
	}

	private ToolCallback callback() {
		for (ToolCallback callback : MethodToolCallbackProvider.builder()
			.toolObjects(this.aiTools)
			.build()
			.getToolCallbacks()) {
			if (GenerativeFormRules.TOOL_NAME.equals(callback.getToolDefinition().name())) {
				return callback;
			}
		}
		throw new AssertionError("未找到工具：" + GenerativeFormRules.TOOL_NAME);
	}

	private static List<String> fieldNames(JsonNode node) {
		List<String> names = new ArrayList<>();
		node.fieldNames().forEachRemaining(names::add);
		return names;
	}

	/** 解开 {@code $ref}：victools 可能把重复类型放在文档根或参数级 {@code $defs}。 */
	private static JsonNode deref(JsonNode root, JsonNode node) {
		String ref = node.path("$ref").asText();
		if (ref.isEmpty()) {
			return node;
		}
		JsonNode resolved = root.at(ref.substring(1));
		if (resolved.isMissingNode()) {
			resolved = root.path("properties").path("form").at(ref.substring(1));
		}
		return resolved;
	}

	private static List<String> textValues(JsonNode array) {
		List<String> values = new ArrayList<>();
		array.forEach(element -> values.add(element.asText()));
		return values;
	}

	/** 被拒判定的公共形态：不接受、码正确、原因非空、可渲染文本带码与原因清单。 */
	private static void assertRejected(FrontendToolGuard.Verdict verdict, String code) {
		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(code);
		assertThat(verdict.reasons()).isNotEmpty();
		assertThat(verdict.render()).startsWith(code).contains("被拒原因");
	}

}
