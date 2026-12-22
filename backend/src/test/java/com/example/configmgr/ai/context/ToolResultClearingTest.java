package com.example.configmgr.ai.context;

import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1 工具结果清除（T 组：C-15 / C-16 / C-19 / C-20，设计稿 §5.4）。
 *
 * <h2>这组的红线</h2>
 * <ol>
 * <li><b>不删消息</b>：条数必须不变 —— 删消息是孤儿对（{@code tool} 没有对应
 * {@code tool_calls} ⇒ 上游 400）的最常见成因；</li>
 * <li><b>占位符不复用截断标记</b>：{@code ToolResultLimiter#truncated} 的语义是"结果过长被截断"，
 * 复用会让"已清理"被误判成"被截断"；</li>
 * <li><b>最近 N 对不清理</b>（pin）：模型当下最可能要复用的就是这几对；</li>
 * <li><b>未决 HITL 条目不清理</b>：用户还要在卡片上决策，清掉结果会让"批的是什么"无从复核。</li>
 * </ol>
 */
class ToolResultClearingTest {

	/** 造 n 个"用户提问 → 工具调用 → 工具结果"的轮次（每轮一对）。 */
	private static List<Message> turns(int pairs) {
		List<Message> messages = new ArrayList<>();
		for (int i = 1; i <= pairs; i++) {
			messages.add(new UserMessage("第 " + i + " 个问题"));
			messages.add(AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall("c-" + i, "function", "list_tasks", "{}")))
				.build());
			messages.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("c-" + i, "list_tasks",
						"任务列表内容".repeat(50) + i)))
				.build());
		}
		return messages;
	}

	private static List<String> responseData(List<Message> messages) {
		List<String> out = new ArrayList<>();
		for (Message message : messages) {
			if (message instanceof ToolResponseMessage tool) {
				tool.getResponses().forEach(response -> out.add(response.responseData()));
			}
		}
		return out;
	}

	/** null 历史 ⇒ 空方案（空消息表、未清任何结果、省 0 token），不抛异常。 */
	@Test
	void nullMessagesYieldEmptyPlan() {
		ToolResultClearing.Plan plan = ToolResultClearing.plan(null, 3, Set.of(), Set.of());

		assertThat(plan.messages()).isEmpty();
		assertThat(plan.cleared()).isEmpty();
		assertThat(plan.savedTokens()).isZero();
		assertThat(plan.isChanged()).isFalse();
	}

	/** C-15：6 对、keep=5 ⇒ 只清最旧 1 对；<b>消息条数不变</b>。kill：实现成删消息 ⇒ 条数断言红。 */
	@Test
	void c15OnlyTheOldestPairIsClearedAndNoMessageIsDropped() {
		List<Message> messages = turns(6);
		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 5, Set.of());

		assertThat(plan.isChanged()).isTrue();
		assertThat(plan.clearedIds()).containsExactly("c-1");
		assertThat(plan.messages()).as("消息条数必须不变（删消息 = 孤儿对）").hasSameSizeAs(messages);
		assertThat(plan.messages()).extracting(Message::getMessageType)
			.containsExactlyElementsOf(messages.stream().map(Message::getMessageType).toList());
		// 配对的 assistant(tool_calls) 原样保留
		assertThat(plan.messages()).filteredOn(AssistantMessage.class::isInstance)
			.allSatisfy(message -> assertThat(((AssistantMessage) message).getToolCalls()).hasSize(1));
	}

	/** B5：占位符是固定中性串，不含工具名 / token 估算 / toolCallId / 内部台账键。 */
	@Test
	void c16PlaceholderIsNeutralWithoutTechnicalIdentifiers() {
		List<Message> messages = turns(6);
		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 5, Set.of());
		String placeholder = responseData(plan.messages()).get(0);

		assertThat(placeholder).isEqualTo("[较早的工具结果已清理；当前内容不代表原始结果全文]");
		assertThat(placeholder).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT)
			.doesNotContain("list_tasks")
			.doesNotContain("toolCallId")
			.doesNotContain("tokens")
			.doesNotContain("ai:ledger")
			.doesNotContain("原文见台账");
		ToolResultLimiter limiter = new ToolResultLimiter(new com.example.configmgr.ai.config.AiProperties());
		assertThat(limiter.isTruncated(placeholder)).as("不得复用截断标记（语义不同）").isFalse();
		assertThat(placeholder).doesNotContain(ToolResultLimiter.TRUNCATION_MARKER);
	}

	/** 文案改版（2026-10-22）：旧前缀不再算"已清除"⇒ 旧历史被改写一次落到新文案，之后稳定。 */
	@Test
	void legacyPlaceholderIsRewrittenOnceIntoTheNewText() {
		String legacy = "[tool_result 已清理：list_tasks · ≈120 tokens · toolCallId=c-9 · 原文见台账 ai:ledger:run-l1]";
		List<Message> messages = List.of(
				AssistantMessage.builder()
					.content("")
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-9", "function", "list_tasks", "{}")))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-9", "list_tasks", legacy)))
					.build(),
				new UserMessage("继续"));

		assertThat(ToolResultClearing.isAlreadyCleared(legacy)).as("不认识的旧文案不当作已清除").isFalse();

		ToolResultClearing.Plan first = ToolResultClearing.plan(messages, 0, Set.of());
		assertThat(first.clearedIds()).containsExactly("c-9");
		assertThat(responseData(first.messages()).get(0)).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT)
			.doesNotContain("ai:ledger");

		assertThat(ToolResultClearing.plan(first.messages(), 0, Set.of()).cleared()).as("改写只发生一次")
			.isEmpty();
	}

	/** 旧版占位符不再识别（不保留旧数据兼容）：旧文案按普通原文处理。 */
	@Test
	void legacyPlaceholdersAreNoLongerRecognized() {
		assertThat(ToolResultClearing.isAlreadyCleared("[较早的工具结果已清理]")).isFalse();
		assertThat(ToolResultClearing.isAlreadyCleared(
				"[工具结果已清除：list_tasks · ≈120 tokens · toolCallId=c-1]")).isFalse();
		assertThat(ToolResultClearing.isAlreadyCleared(ToolResultClearing.PLACEHOLDER_TEXT)).isTrue();
	}

	/** 现行占位符仅按精确文本识别：普通文本前缀碰撞不得误判为已清除。 */
	@Test
	void onlyExactCurrentPlaceholderIsRecognized() {
		assertThat(ToolResultClearing.isAlreadyCleared(ToolResultClearing.PLACEHOLDER_TEXT + "：补充正文")).isFalse();
		assertThat(ToolResultClearing.isAlreadyCleared("前缀" + ToolResultClearing.PLACEHOLDER_TEXT)).isFalse();
		assertThat(ToolResultClearing.isAlreadyCleared(ToolResultClearing.PLACEHOLDER_TEXT + " ")).isFalse();
		assertThat(ToolResultClearing.isAlreadyCleared(ToolResultClearing.PLACEHOLDER_TEXT)).isTrue();
	}

	/** 前缀碰撞的普通结果必须按原文照常清除，不能被误当成已清除而跳过。 */
	@Test
	void prefixCollisionResultIsStillClearedAsRawText() {
		String collision = ToolResultClearing.PLACEHOLDER_TEXT + "（原始结果补充）";
		List<Message> messages = List.of(
				AssistantMessage.builder()
					.content("")
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-x", "function", "list_tasks", "{}")))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-x", "list_tasks", collision)))
					.build(),
				new UserMessage("继续"));

		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 0, Set.of());

		assertThat(plan.clearedIds()).containsExactly("c-x");
		assertThat(responseData(plan.messages()).get(0)).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT);
	}

	/** 幂等：已清除的占位符不再重复清除（重复跑压缩不该反复记账）。 */
	@Test
	void alreadyClearedPlaceholdersAreNotClearedAgain() {
		ToolResultClearing.Plan first = ToolResultClearing.plan(turns(6), 5, Set.of());
		ToolResultClearing.Plan second = ToolResultClearing.plan(first.messages(), 5, Set.of());

		assertThat(second.isChanged()).isFalse();
		assertThat(second.cleared()).isEmpty();
	}

	/** C-19：keep-tool-pairs 生效 —— 6 对只清 1 对；keep=0 时全清。kill：keepPairs 失效 ⇒ 多清。 */
	@Test
	void c19KeepPairsBoundsTheClearing() {
		assertThat(ToolResultClearing.plan(turns(3), 5, Set.of()).isChanged())
			.as("3 对 <= keep 5 ⇒ 一对都不清").isFalse();

		ToolResultClearing.Plan all = ToolResultClearing.plan(turns(6), 0, Set.of());
		assertThat(all.clearedIds()).containsExactly("c-1", "c-2", "c-3", "c-4", "c-5", "c-6");
	}

	/** C-20：未决 HITL 条目所在的工具结果不清（P3）；保护不扩大 pin 窗口。kill：不查 pendings ⇒ 清掉待审批对。 */
	@Test
	void c20PendingHitlToolResultsAreNeverCleared() {
		// keep=4 ⇒ 候选 = c-1, c-2；c-1 受保护 ⇒ 只清 c-2
		ToolResultClearing.Plan plan = ToolResultClearing.plan(turns(6), 4, Set.of("c-1"));
		assertThat(plan.clearedIds()).as("c-1 受保护 ⇒ 清下一条最旧的（且不因保护而多清一条）").containsExactly("c-2");
		assertThat(responseData(plan.messages()).get(0)).isEqualTo("任务列表内容".repeat(50) + 1);

		// keep=5 ⇒ 候选只有 c-1，而它受保护 ⇒ 一条都不清（保护不把窗口往后推）
		assertThat(ToolResultClearing.plan(turns(6), 5, Set.of("c-1")).clearedIds()).isEmpty();
	}

	/** 估算口径：savedTokens 为正且小于原文本量。 */
	@Test
	void savedTokensIsPositiveAndBounded() {
		ToolResultClearing.Plan plan = ToolResultClearing.plan(turns(6), 5, Set.of());

		assertThat(plan.savedTokens()).isGreaterThan(0);
		assertThat(plan.savedTokens()).isLessThan(ContextEstimator.estimate("任务列表内容".repeat(50) + 1));
	}

	/**
	 * C13 / R2：小结果的占位符反而更长 ⇒ {@code savedTokens} 必须为 <b>0</b>，不得为负。
	 *
	 * <p>判据值按它递推（{@code nextEst -= savedTokens}）：负数会把"没省"算成"变多了"，
	 * 于是清完一轮反而更容易再触发下一轮清/截。上限是"不许粉饰省了"，下限是"不许倒扣"。
	 */
	@Test
	void savedTokensNeverGoesNegativeWhenThePlaceholderIsLonger() {
		List<ToolResponseMessage.ToolResponse> tiny = List.of(
				new ToolResponseMessage.ToolResponse("c-1", "list_tasks", "短"),
				new ToolResponseMessage.ToolResponse("c-2", "list_tasks", "也短"));
		List<Message> messages = List.of(
				AssistantMessage.builder()
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_tasks", "{}"),
							new AssistantMessage.ToolCall("c-2", "function", "list_tasks", "{}")))
					.build(),
				ToolResponseMessage.builder().responses(tiny).build(),
				new UserMessage("新问题"));

		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 1, Set.of());

		assertThat(plan.isChanged()).isTrue();
		assertThat(plan.savedTokens()).as("占位符更长 ⇒ 0，不得为负").isZero();
	}

	/** 空历史/无工具结果 ⇒ 不动（不得返回 null 列表）。 */
	@Test
	void noOpOnEmptyOrToolFreeHistory() {
		assertThat(ToolResultClearing.plan(List.of(), 5, Set.of()).isChanged()).isFalse();
		assertThat(ToolResultClearing.plan(List.of(new UserMessage("你好")), 5, Set.of()).isChanged()).isFalse();
		assertThat(ToolResultClearing.plan(null, 5, Set.of()).isChanged()).isFalse();
	}

	/**
	 * B1 / I6：其他活跃 run 的工具结果不清（那些轮可能还没收尾，正需要同一份现场）。
	 *
	 * <p>本 run 由调用方从受保护集合中剔除，故这里只保护 {@code run-other}。
	 */
	@Test
	void otherActiveRunsToolResultsAreNotCleared() {
		List<Message> messages = new ArrayList<>();
		for (int i = 1; i <= 4; i++) {
			messages.add(new UserMessage("第 " + i + " 个问题"));
			messages.add(AssistantMessage.builder()
				.toolCalls(List.of(new AssistantMessage.ToolCall("c-" + i, "function", "list_tasks", "{}")))
				.build());
			messages.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("c-" + i, "list_tasks",
						"任务列表内容".repeat(50) + i)))
				.metadata(Map.of("runId", i == 1 ? "run-other" : "run-self"))
				.build());
		}

		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 2, Set.of(), Set.of("run-other"));

		assertThat(plan.clearedIds()).as("受保护 run 的最旧结果跳过，清下一个").containsExactly("c-2");
		assertThat(responseData(plan.messages()).get(0)).isEqualTo(responseData(messages).get(0));
	}

	/** 一条 ToolResponseMessage 里多份响应：只清该清的那几份，消息本身与其余响应不动。 */
	@Test
	void partiallyClearedMessageKeepsItsOtherResponses() {
		ToolResponseMessage multi = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "a", "第一份".repeat(50)),
					new ToolResponseMessage.ToolResponse("c-2", "b", "第二份".repeat(50))))
			.build();
		List<Message> messages = List.of(multi, new UserMessage("继续"));

		ToolResultClearing.Plan plan = ToolResultClearing.plan(messages, 1, Set.of());

		assertThat(plan.clearedIds()).containsExactly("c-1");
		List<String> data = responseData(plan.messages());
		assertThat(data.get(0)).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT);
		assertThat(data.get(1)).isEqualTo("第二份".repeat(50));
	}

}
