package com.example.configmgr.ai.memory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话记忆窗口的按轮合并（纯函数）：<b>挂起轮 A 与新轮 B 的整窗覆盖互删</b>。
 *
 * <h2>被钉住的缺陷</h2>
 * 会话只有一份 Redis 窗口，每个 run 持有自己的快照历史并在终局<b>整窗覆盖</b>：
 * <ul>
 * <li>A 挂起（等人确认）→ 用户开了 B → B 成功落窗；之后 A 续跑收敛 ⇒ <b>B 的整轮从 /history 消失</b>；</li>
 * <li>反序（B 先收敛、A 后收敛）同理删掉 A 的回答；取消轮也一样（取消同样是"一轮终局"）。</li>
 * </ul>
 * 规格明确允许"挂起期间开新轮"（不退回跨 park 持锁，也不恢复数据库历史），因此唯一可行的口径是：
 * 窗口按 run 分块、只替换/追加<b>本 run 的块</b>、块间按本轮起点有序，裁剪不拆 tool 配对。
 *
 * <p>本用例只断言<b>最终窗口内容</b>（消息正文、顺序、归属与 metadata），不断言内部调用。
 */
class RunMemoryMergeTest {

	private static final MemoryTurn A = new MemoryTurn("run-a", 1_000L);

	private static final MemoryTurn B = new MemoryTurn("run-b", 2_000L);

	private static final int WINDOW = 40;

	private static final String CLEARED_PLACEHOLDER =
			com.example.configmgr.ai.context.ToolResultClearing.PLACEHOLDER_TEXT;

	@Test
	void earlierRunConvergingAfterTheLaterOneKeepsBothBlocksInStartOrder() {
		List<Message> window = RunMemoryMerge.merge(List.of(), history("B问", "B答"), B, true, WINDOW);

		window = RunMemoryMerge.merge(window, history("A问", "A答"), A, true, WINDOW);

		assertThat(texts(window)).as("A 后收敛不得删掉 B 的整轮，且按本轮起点排在 B 之前")
			.containsExactly("A问", "A答", "B问", "B答");
	}

	@Test
	void laterRunConvergingLastKeepsTheEarlierRunsAnswer() {
		List<Message> window = RunMemoryMerge.merge(List.of(), history("A问", "A答"), A, true, WINDOW);

		window = RunMemoryMerge.merge(window, history("B问", "B答"), B, true, WINDOW);

		assertThat(texts(window)).as("B 后收敛不得删掉 A 的回答").containsExactly("A问", "A答", "B问", "B答");
	}

	@Test
	void cancelledRunAndSuccessfulRunBothStayInTheWindow() {
		List<Message> cancelled = List.of(user("A问"),
				AssistantMessage.builder().content("A 的半截").properties(Map.of("stopped", true)).build());
		List<Message> success = history("B问", "B答");

		List<Message> window = RunMemoryMerge.merge(
				RunMemoryMerge.merge(List.of(), cancelled, A, true, WINDOW), success, B, true, WINDOW);

		assertThat(texts(window)).containsExactly("A问", "A 的半截", "B问", "B答");
		assertThat(window.get(1).getMetadata()).as("取消轮的 stopped 标记不得被合并吃掉").containsEntry("stopped", true);
		assertThat(RunMemoryMerge.runIdOf(window.get(1))).as("取消轮仍是 A 的块").isEqualTo(A.runId());
		assertThat(RunMemoryMerge.runIdOf(window.get(3))).isEqualTo(B.runId());
	}

	@Test
	void advisorAppendOfOneRunNeverOverwritesAnotherRun() {
		List<Message> window = RunMemoryMerge.merge(List.of(), history("A问", "A答"), A, true, WINDOW);

		window = RunMemoryMerge.merge(window, List.of(user("B问")), B, false, WINDOW);

		assertThat(texts(window)).as("advisor 的增量写只能追加到 B 的块").containsExactly("A问", "A答", "B问");
	}

	@Test
	void replacingARunBlockDoesNotTruncateAnotherRunsNewerMessages() {
		// B 的块在 A 读到它之后又长了一条（续跑继续写）：A 的历史里只有 B 的前两条。
		List<Message> bBlock = new ArrayList<>(history("B问", "B答"));
		bBlock.add(assistant("B续"));
		List<Message> window = RunMemoryMerge.merge(List.of(), bBlock, B, true, WINDOW);
		List<Message> aStaleHistory = new ArrayList<>(List.of(user("A问")));
		aStaleHistory.addAll(stamped(history("B问", "B答"), B));

		window = RunMemoryMerge.merge(window, aStaleHistory, A, true, WINDOW);

		assertThat(texts(window)).as("别的 run 的块以当前窗口为准（A 手里的旧副本不得截断 B）")
			.containsExactly("A问", "B问", "B答", "B续");
	}

	@Test
	void unownedMessagesGetTheWritingRunsOwnershipOnce() {
		List<Message> window = RunMemoryMerge.merge(List.of(), List.of(user("旧的无归属消息")), A, true, WINDOW);

		assertThat(RunMemoryMerge.runIdOf(window.get(0))).isEqualTo(A.runId());
		assertThat(RunMemoryMerge.turnStartedAtOf(window.get(0))).isEqualTo(A.turnStartedAtMs());

		List<Message> again = RunMemoryMerge.merge(window, List.of(window.get(0)), A, true, WINDOW);
		assertThat(RunMemoryMerge.runIdOf(again.get(0))).as("已经带归属的消息不得被重新盖章").isEqualTo(A.runId());
	}

	/** metadata 为 null 的消息也能盖章：原消息不变，新消息带 runId/本轮起点。 */
	@Test
	void nullMetadataMessageGetsOwnershipWithoutMutatingTheOriginal() {
		UserMessage original = new MetadataLessUserMessage("无 metadata 消息");

		Message stamped = RunMemoryMerge.stamp(original, B);

		assertThat(original.getMetadata()).isNull();
		assertThat(stamped).isNotSameAs(original);
		assertThat(RunMemoryMerge.runIdOf(stamped)).isEqualTo(B.runId());
		assertThat(RunMemoryMerge.turnStartedAtOf(stamped)).isEqualTo(B.turnStartedAtMs());
		assertThat(stamped.getText()).isEqualTo("无 metadata 消息");
	}

	@Test
	void emptyHistoryRemovesOnlyThisRunsBlock() {
		List<Message> window = RunMemoryMerge.merge(List.of(), history("A问", "A答"), A, true, WINDOW);
		window = RunMemoryMerge.merge(window, history("B问", "B答"), B, true, WINDOW);

		List<Message> afterEmptyConverge = RunMemoryMerge.merge(window, List.of(), A, true, WINDOW);

		assertThat(texts(afterEmptyConverge)).as("空窗收敛只清本 run（B 的成功轮不得被删）")
			.containsExactly("B问", "B答");
	}

	/**
	 * <b>压缩摘要（L2 合成前缀）不得被轮末收敛收养</b>（KQC C-13 回归）。
	 *
	 * <p>压缩把摘要写在窗口最前；若收敛时按"无归属消息"把它盖成本轮的 runId，它就会随本轮的块排到
	 * 窗口中间 —— 之后既不会被后续 L2 折叠（落进 keep-recent-turns 的 pin 区），又占掉一个 pin 位置，
	 * 窗口再也压不下去（台账说压了、占用不降）。摘要必须留在最前且不带任何 run 归属。
	 */
	@Test
	void compactionDigestStaysAtTheHeadAndIsNeverAdoptedByTheConvergingRun() {
		Message digest = digest("摘要正文");
		// 压缩写下的窗口 = 摘要 + 上一轮（B）的块
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(digest, user("B问"), assistant("B答")), B, true, WINDOW);

		// 本轮（A）轮末收敛：历史里带着同一条摘要
		List<Message> afterConverge = RunMemoryMerge.merge(window,
				List.of(digest, user("A问"), assistant("A答")), A, true, WINDOW);

		assertThat(afterConverge.get(0)).as("摘要必须仍在窗口最前").isSameAs(digest);
		assertThat(RunMemoryMerge.runIdOf(afterConverge.get(0))).as("摘要不得被任何 run 收养").isNull();
		assertThat(texts(afterConverge)).as("摘要最前，其余块按本轮起点排序").containsExactly("摘要正文", "A问", "A答", "B问",
				"B答");
	}

	/** 摘要不进 pin 计数：下一轮收敛不会再加一份，窗口里始终只有一条摘要。 */
	@Test
	void repeatedConvergenceKeepsASingleDigestAtTheHead() {
		Message digest = digest("摘要正文");
		MemoryTurn old = new MemoryTurn("run-old", 500L);
		List<Message> window = RunMemoryMerge.merge(List.of(), List.of(digest, user("旧问题"), assistant("旧回答")), old,
				true, WINDOW);
		window = RunMemoryMerge.merge(window, List.of(digest, user("A问"), assistant("A答")), A, true, WINDOW);
		window = RunMemoryMerge.merge(window, List.of(digest, user("B问"), assistant("B答")), B, true, WINDOW);

		assertThat(window.stream().filter(RunMemoryMerge::isCompactionDigest)).as("摘要不得累积")
			.hasSize(1);
		assertThat(window.get(0)).as("摘要仍在最前").isSameAs(digest);
		assertThat(texts(window)).containsExactly("摘要正文", "旧问题", "旧回答", "A问", "A答", "B问", "B答");
	}

	/** 未带摘要的旧轮（迟到的收敛）不得把窗口里已有的摘要冲掉。 */
	@Test
	void aLateRunWithoutADigestDoesNotDropTheExistingDigest() {
		Message digest = digest("摘要正文");
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(digest, user("旧问题"), assistant("旧回答")), A, true, WINDOW);

		List<Message> afterLate = RunMemoryMerge.merge(window, List.of(user("迟到问题"), assistant("迟到回答")), B, true,
				WINDOW);

		assertThat(afterLate.stream().filter(RunMemoryMerge::isCompactionDigest)).hasSize(1);
		assertThat(texts(afterLate)).containsExactly("摘要正文", "旧问题", "旧回答", "迟到问题", "迟到回答");
	}

	@Test
	void aLateOlderDigestCannotReplaceANewerDigest() {
		Message oldDigest = digestAt("旧摘要", 1_000L);
		Message newDigest = digestAt("新摘要", 2_000L);
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(newDigest, user("保留问题"), assistant("保留回答")), B, true, WINDOW);

		List<Message> after = RunMemoryMerge.merge(window, List.of(oldDigest, user("A问"), assistant("A答")), A, true,
				WINDOW);

		assertThat(after.get(0)).as("迟到旧摘要不得回滚较新的折叠范围").isSameAs(newDigest);
		assertThat(texts(after)).containsExactly("新摘要", "A问", "A答", "保留问题", "保留回答");
	}

	@Test
	void aNewerDigestReplacesTheOlderDigest() {
		Message oldDigest = digestAt("旧摘要", 1_000L);
		Message newDigest = digestAt("新摘要", 2_000L);
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(oldDigest, user("保留问题"), assistant("保留回答")), B, true, WINDOW);

		List<Message> after = RunMemoryMerge.merge(window, List.of(newDigest, user("A问"), assistant("A答")), A, true,
				WINDOW);

		assertThat(after.get(0)).as("较新的摘要仍可正常推进").isSameAs(newDigest);
		assertThat(texts(after)).containsExactly("新摘要", "A问", "A答", "保留问题", "保留回答");
	}

	/**
	 * <b>轮内 L1 清除（别的 run 的工具结果）不得被按 run 合并还原成原文</b>（KQC C-13 回归）。
	 *
	 * <p>工具预算的轮内清除只改"本轮请求"里的历史副本：被清的结果大多属于<b>别的 run</b>。轮末收敛
	 * 按 run 合并时若整块保留窗口里的旧块，清除就被丢掉 —— 窗口里原文还在，下一轮再清一次，永远压不
	 * 下去（台账说清了、占用不降，L3 也就永远"清一下就够了"，谱系停在 L2）。
	 *
	 * <p>因此清除是<b>会话级单调事实</b>：占位符版本永远优先于原文版本，任何写者都不许把它还原。
	 */
	@Test
	void aClearedToolResultIsNeverRestoredToItsRawTextByAnotherRunsConverge() {
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(user("B问"), toolCall("B1", "c-b"), toolResult("c-b", "原文结果")), B, true, WINDOW);
		// 本轮（A）的历史里，同一条结果已被轮内 L1 换成占位符（归属仍是 B）
		List<Message> history = new ArrayList<>(replaceResult(window, "c-b", CLEARED_PLACEHOLDER));
		history.add(user("A问"));
		history.add(assistant("A答"));

		List<Message> after = RunMemoryMerge.merge(window, history, A, true, WINDOW);

		assertThat(toolResponse(after, "c-b")).as("占位符是会话级单调事实，不得被旧块还原成原文")
			.isEqualTo(CLEARED_PLACEHOLDER);
		assertThat(texts(after)).as("原文不得在窗口里留下第二份").doesNotContain("原文结果");
	}

	@Test
	void legacyPlaceholderDoesNotOverrideRawWindowResult() {
		String previous = "[较早的工具结果已清理]";
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(user("B问"), toolCall("B1", "c-b"), toolResult("c-b", "原文结果")), B, true, WINDOW);
		List<Message> history = new ArrayList<>(replaceResult(window, "c-b", previous));
		history.add(user("A问"));
		history.add(assistant("A答"));

		List<Message> after = RunMemoryMerge.merge(window, history, A, true, WINDOW);

		assertThat(toolResponse(after, "c-b")).as("旧版占位符不再识别为已清除，不得覆盖原文").isEqualTo("原文结果");
	}

	@Test
	void prefixedLookalikeDoesNotOverrideRawWindowResult() {
		String lookalike = CLEARED_PLACEHOLDER + " 追加正文";
		List<Message> window = RunMemoryMerge.merge(List.of(),
				List.of(user("B问"), toolCall("B1", "c-b"), toolResult("c-b", "原文结果")), B, true, WINDOW);
		List<Message> history = new ArrayList<>(replaceResult(window, "c-b", lookalike));
		history.add(user("A问"));
		history.add(assistant("A答"));

		List<Message> after = RunMemoryMerge.merge(window, history, A, true, WINDOW);

		assertThat(toolResponse(after, "c-b")).as("前缀相似文本不得被当作占位符").isEqualTo("原文结果");
	}

	@Test
	void aRawCopyInTheWindowNeverOverridesAPlaceholderFromTheIncomingHistory() {
		// 反序也成立：窗口里已是占位符、迟到的旧轮历史里还是原文 ⇒ 保留占位符
		List<Message> clearedWindow = RunMemoryMerge.merge(List.of(),
				List.of(user("B问"), toolCall("B1", "c-b"), toolResult("c-b", "原文结果")), B, true, WINDOW);
		List<Message> window = new ArrayList<>(replaceResult(clearedWindow, "c-b", CLEARED_PLACEHOLDER));
		List<Message> staleHistory = new ArrayList<>(clearedWindow);
		staleHistory.add(user("A问"));
		staleHistory.add(assistant("A答"));

		List<Message> after = RunMemoryMerge.merge(window, staleHistory, A, true, WINDOW);

		assertThat(toolResponse(after, "c-b")).as("迟到的原文不得覆盖已清除的占位符")
			.isEqualTo(CLEARED_PLACEHOLDER);
	}

	@Test
	void aRawCopyFromTheSameRunNeverOverridesItsClearedWindowResult() {
		List<Message> rawWindow = RunMemoryMerge.merge(List.of(),
				List.of(user("A问"), toolCall("A1", "c-a"), toolResult("c-a", "A原文结果")), A, true, WINDOW);
		List<Message> clearedWindow = replaceResult(rawWindow, "c-a", CLEARED_PLACEHOLDER);
		List<Message> staleSameRun = new ArrayList<>(rawWindow);
		staleSameRun.add(assistant("A迟到的回答"));

		List<Message> after = RunMemoryMerge.merge(clearedWindow, staleSameRun, A, true, WINDOW);

		assertThat(toolResponse(after, "c-a")).as("本 run 块被替换时也不得恢复已清除原文")
			.isEqualTo(CLEARED_PLACEHOLDER);
	}

	/**
	 * <b>无归属旧消息不得被替换写整段删掉</b>（迁移期/旧版本写下的消息没有 runId）。
	 *
	 * <p>替换写只会带来<b>本轮</b>的历史：窗口里那些不在本轮历史里的无归属消息若被当成"已经在历史里"
	 * 丢掉，就会整段丢失旧会话内容。它们必须原样留在窗口（且不得被盖成本轮的 runId）。
	 */
	@Test
	void legacyMessagesOutsideTheIncomingHistorySurviveAReplaceWrite() {
		List<Message> legacyWindow = List.of(user("旧会话问题"), assistant("旧会话回答"));

		List<Message> after = RunMemoryMerge.merge(legacyWindow, history("B问", "B答"), B, true, WINDOW);

		assertThat(texts(after)).as("无归属旧消息必须保留，且排在最前").containsExactly("旧会话问题", "旧会话回答", "B问", "B答");
		assertThat(RunMemoryMerge.runIdOf(after.get(0))).as("保留的旧消息不得被误归本轮").isNull();
		assertThat(RunMemoryMerge.runIdOf(after.get(1))).isNull();
		assertThat(RunMemoryMerge.runIdOf(after.get(2))).isEqualTo(B.runId());
	}

	/** 本轮历史里已经带着同一批旧消息 ⇒ 保留的那份不能与它重复（按类型+正文+toolCallId 去重）。 */
	@Test
	void legacyMessagesCarriedInTheHistoryAreNotDuplicated() {
		List<Message> legacyWindow = List.of(user("旧会话问题"), assistant("旧会话回答"));
		List<Message> incoming = new ArrayList<>(legacyWindow);
		incoming.addAll(history("B问", "B答"));

		List<Message> after = RunMemoryMerge.merge(legacyWindow, incoming, B, true, WINDOW);

		assertThat(texts(after)).as("旧消息只能出现一次").containsExactly("旧会话问题", "旧会话回答", "B问", "B答");
	}

	/** 工具结果也一样：内容相同（同一 toolCallId）的旧消息不重复。 */
	@Test
	void legacyToolResultsAreDeduplicatedByToolCallId() {
		List<Message> legacyWindow = List.of(user("旧会话问题"), toolCall("T1", "c-old"), toolResult("c-old", "旧结果"));
		List<Message> incoming = new ArrayList<>(legacyWindow);
		incoming.addAll(history("B问", "B答"));

		List<Message> after = RunMemoryMerge.merge(legacyWindow, incoming, B, true, WINDOW);

		assertThat(after.stream().filter(m -> m instanceof ToolResponseMessage)).as("旧工具结果只保留一条").hasSize(1);
		assertThat(toolResponse(after, "c-old")).isEqualTo("旧结果");
		assertThat(texts(after)).containsExactly("旧会话问题", "T1", "", "B问", "B答");
	}

	/** 占位符精确文本与清除生产方（{@code ToolResultClearing#PLACEHOLDER_TEXT}）必须同源。 */
	@Test
	void clearedPlaceholderMatchesTheProducerConstant() {
		assertThat(RunMemoryMerge.CLEARED_TOOL_RESULT_PLACEHOLDER)
			.isEqualTo(com.example.configmgr.ai.context.ToolResultClearing.PLACEHOLDER_TEXT);
	}

	/** 摘要的 metadata 键与压缩生产方（{@code ContextEstimator#COMPACTED_KEY}）必须同源。 */
	@Test
	void digestMarkerMatchesTheProducerKey() {
		assertThat(RunMemoryMerge.COMPACTED_KEY)
			.isEqualTo(com.example.configmgr.ai.context.ContextEstimator.COMPACTED_KEY);
	}

	@Test
	void windowTrimNeverStartsWithAnOrphanToolResultAndKeepsThePair() {
		// [u1, a1(tool), t1, a2(tool), t2, a3]，窗口上限 4 ⇒ 丢弃前 2 条会落在 t1（TOOL）上。
		List<Message> history = List.of(user("u1"), toolCall("a1", "c1"), toolResult("c1", "r1"), toolCall("a2", "c2"),
				toolResult("c2", "r2"), assistant("a3"));

		List<Message> window = RunMemoryMerge.merge(List.of(), history, A, true, 4);

		assertThat(window.size()).isLessThanOrEqualTo(4);
		assertThat(window.get(0).getMessageType()).as("窗口首条不得是孤立 TOOL（上游会 400）")
			.isNotEqualTo(MessageType.TOOL);
		assertThat(window.get(0)).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) window.get(0)).getToolCalls()).as("裁剪不得拆散 tool 配对").hasSize(1);
		assertThat(window.get(1).getMessageType()).isEqualTo(MessageType.TOOL);
		assertThat(window.get(1)).isInstanceOf(ToolResponseMessage.class);
		assertThat(((ToolResponseMessage) window.get(1)).getResponses())
			.as("tool 结果与它的 tool_calls 一起留在窗口里")
			.singleElement()
			.satisfies(response -> assertThat(response.responseData()).isEqualTo("r2"));
		assertThat(texts(window)).containsExactly("a2", "", "a3");
	}

	@Test
	void unknownTurnStartIsOrderedAsNewRatherThanAsTheOldest() {
		List<Message> window = RunMemoryMerge.merge(List.of(), history("A问", "A答"), A, true, WINDOW);

		window = RunMemoryMerge.merge(window, history("B问", "B答"), new MemoryTurn("run-b", 0L), true, WINDOW);

		assertThat(texts(window)).as("起点未知（旧信封/无归属）不得把新块插到最前面")
			.containsExactly("A问", "A答", "B问", "B答");
	}

	@Test
	void blockOrderIsDeterministicOnEqualTurnStarts() {
		MemoryTurn sameA = new MemoryTurn("run-a", 5_000L);
		MemoryTurn sameB = new MemoryTurn("run-b", 5_000L);

		List<Message> first = RunMemoryMerge.merge(
				RunMemoryMerge.merge(List.of(), history("A问", "A答"), sameA, true, WINDOW), history("B问", "B答"), sameB,
				true, WINDOW);
		List<Message> second = RunMemoryMerge.merge(
				RunMemoryMerge.merge(List.of(), history("B问", "B答"), sameB, true, WINDOW), history("A问", "A答"), sameA,
				true, WINDOW);

		assertThat(texts(first)).as("同一毫秒起步也要有唯一顺序（按 runId 定序）").isEqualTo(texts(second));
	}

	// ── 摘要 pin 与裁剪切口 ────────────────────────────────────────────────

	/** 摘要不计入 maxMessages：4 条正文 + 1 条摘要 ⇒ 上限 4 时摘要保留、正文仍可留 4 条。 */
	@Test
	void digestIsPinnedAndDoesNotCountTowardsMaxMessages() {
		List<Message> window = new ArrayList<>();
		window.add(digest("摘要"));
		window.addAll(history("u1", "a1"));
		window.addAll(history("u2", "a2"));
		window.addAll(history("u3", "a3"));

		List<Message> trimmed = RunMemoryMerge.trimKeepingToolPairs(window, 4, new HashSet<>());

		assertThat(trimmed).hasSize(5);
		assertThat(RunMemoryMerge.isCompactionDigest(trimmed.getFirst())).isTrue();
		assertThat(texts(trimmed.subList(1, trimmed.size()))).containsExactly("u2", "a2", "u3", "a3");
	}

	/** 有后续 USER 时切口对齐到 USER 起点，不把一轮从 assistant 中间切开。 */
	@Test
	void cutMovesToTheFollowingUserStartInsteadOfMidTurn() {
		List<Message> window = new ArrayList<>();
		window.addAll(history("u1", "a1"));
		window.addAll(history("u2", "a2"));
		window.addAll(history("u3", "a3"));

		List<Message> trimmed = RunMemoryMerge.trimKeepingToolPairs(window, 5, new HashSet<>());

		assertThat(trimmed.getFirst()).isInstanceOf(UserMessage.class);
		assertThat(texts(trimmed)).containsExactly("u2", "a2", "u3", "a3");
	}

	/** 无 USER 时退回 tool-pair 安全位置；若该位置会出空窗则整体不裁（如实超过上限）。 */
	@Test
	void unsafeFallbackWithoutUserKeepsTheWindowInsteadOfReturningEmpty() {
		List<Message> window = List.of(toolCall("a1", "c1"), toolResult("c1", "r1"));

		List<Message> trimmed = RunMemoryMerge.trimKeepingToolPairs(window, 1, new HashSet<>());

		assertThat(trimmed).hasSize(2);
		assertThat(trimmed.getFirst()).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) trimmed.getFirst()).getToolCalls()).as("配对不得被拆").hasSize(1);
	}

	/** 活跃 run 的 pin 与摘要 pin 同时生效：裁不动时连摘要一起原样保留。 */
	@Test
	void pinnedActiveRunAlsoProtectsTheDigest() {
		List<Message> window = new ArrayList<>();
		window.add(digest("摘要"));
		window.addAll(stamped(history("A1", "A2"), A));
		window.addAll(stamped(history("B1", "B2"), B));

		List<Message> trimmed = RunMemoryMerge.trimKeepingToolPairs(window, 2, new HashSet<>(Set.of("run-a")));

		assertThat(RunMemoryMerge.isCompactionDigest(trimmed.getFirst())).isTrue();
		assertThat(texts(trimmed)).contains("A1", "A2").contains("B1", "B2");
	}

	/** 摘要标记只认 Boolean true 或字符串 "true"（忽略大小写），不得接受 Commons 的真值别名。 */
	@Test
	void compactionDigestOnlyAcceptsBooleanTrueOrExactTrueText() {
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("yes"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("on"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("y"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("t"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("1"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted(1))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withoutCompactedFlag())).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted(Boolean.FALSE))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("false"))).isFalse();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted(Boolean.TRUE))).isTrue();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("true"))).isTrue();
		assertThat(RunMemoryMerge.isCompactionDigest(withCompacted("TRUE"))).isTrue();
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private static List<Message> history(String question, String answer) {
		return List.of(user(question), assistant(answer));
	}

	private static List<Message> stamped(List<Message> messages, MemoryTurn turn) {
		List<Message> out = new ArrayList<>(messages.size());
		for (Message message : messages) {
			out.add(RunMemoryMerge.stamp(message, turn));
		}
		return out;
	}

	/** 把指定 toolCallId 的结果正文换成占位符（保留原 metadata，模拟轮内 L1 清除后的历史副本）。 */
	private static List<Message> replaceResult(List<Message> messages, String toolCallId, String placeholder) {
		List<Message> out = new ArrayList<>(messages.size());
		for (Message message : messages) {
			if (message instanceof ToolResponseMessage toolResponse) {
				List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
				for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
					responses.add(toolCallId.equals(response.id())
							? new ToolResponseMessage.ToolResponse(response.id(), response.name(), placeholder)
							: response);
				}
				out.add(ToolResponseMessage.builder().responses(responses).metadata(toolResponse.getMetadata()).build());
			}
			else {
				out.add(message);
			}
		}
		return out;
	}

	/** 窗口里指定 toolCallId 的结果正文（缺失返回空串）。 */
	private static String toolResponse(List<Message> messages, String toolCallId) {
		for (Message message : messages) {
			if (message instanceof ToolResponseMessage toolResponse) {
				for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
					if (toolCallId.equals(response.id())) {
						return response.responseData();
					}
				}
			}
		}
		return "";
	}

	private static List<String> texts(List<Message> messages) {
		return messages.stream().map(Message::getText).toList();
	}

	private static Message user(String text) {
		return new UserMessage(text);
	}

	private static Message assistant(String text) {
		return AssistantMessage.builder().content(text).build();
	}

	/** 压缩摘要（与 {@code RollingSummarizer} 写出的形态一致：UserMessage + {@code compacted=true}）。 */
	private static Message digest(String text) {
		return UserMessage.builder().text(text).metadata(Map.of(RunMemoryMerge.COMPACTED_KEY, true)).build();
	}

	private static Message withCompacted(Object value) {
		return UserMessage.builder().text("x").metadata(Map.of(RunMemoryMerge.COMPACTED_KEY, value)).build();
	}

	private static Message withoutCompactedFlag() {
		return UserMessage.builder().text("x").metadata(Map.of()).build();
	}

	private static Message digestAt(String text, long atMs) {
		return UserMessage.builder()
			.text(text)
			.metadata(Map.of(RunMemoryMerge.COMPACTED_KEY, true, "atMs", atMs))
			.build();
	}

	private static Message toolCall(String text, String callId) {
		return AssistantMessage.builder()
			.content(text)
			.toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", "start_export", "{}")))
			.build();
	}

	private static Message toolResult(String callId, String text) {
		return ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse(callId, "start_export", text)))
			.build();
	}

	/** 外部反序列化边界可能给出 metadata 为 null 的消息；Java 框架消息本身不允许。 */
	private static final class MetadataLessUserMessage extends UserMessage {

		private MetadataLessUserMessage(String text) {
			super(text);
		}

		@Override
		public Map<String, Object> getMetadata() {
			return null;
		}

	}

}
