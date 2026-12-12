package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.RunMemoryMerge;
import com.example.configmgr.ai.observe.AiTrace;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.ToIntFunction;

/**
 * 记忆窗口（记忆窗口批）：<b>token 预算为主 + 条数兜底</b>。
 *
 * <h2>它补的是哪一段</h2>
 * 此前窗口只有条数一个维度（{@code MessageWindowChatMemory#maxMessages=40}）。条数在
 * "短消息为主"的会话里够用，在"长工具结果为主"的会话里却是失真的：40 条可以在一次
 * 大结果工具调用之后就吃掉 3 万 token，也可以在纯寒暄里只占 2 千 token ——
 * 同一个数字，两种体量。本类把窗口的主判据换成 <b>token 预算</b>，条数退化为兜底（上限 + 下限）。
 *
 * <h2>与压缩谱系（L1/L2/L3）的分工（B1：工具结果清理只有一个 mutator）</h2>
 * 两者都动历史，但判据与时机不同，<b>不是同一件事的两种写法</b>：
 * <ul>
 * <li>{@link ContextCompactor} 判的是"<b>下一次请求会不会撞到模型上限</b>"（对
 * {@code limit − reserve} 取比，70/80/95%），是所有上下文（含 system、tools）的<b>安全网</b>；
 * 轮首/续跑的 L1 工具结果清除<b>只由它执行</b>（含 pin 窗口、HITL、活跃 run 保护与记账/归档；
 * 轮内工具回环有 {@code SpToolCallingManager} 自己的入口与同一套清除函数）；</li>
 * <li>本类判的是"<b>从记忆里读出来的历史本身该有多长</b>"（绝对 token 预算，与模型上限无关），
 * 只做<b>按 turn 整轮淘汰</b>，不改写任何消息内容；越预算且淘汰到下限仍不够时只
 * {@link Plan#stillOverBudget() 如实上报}，由调用方把 {@code l1Due} 交给 {@link ContextCompactor}
 * 做一次 L1 —— 同一份工具结果不会被两个 mutator 各清一次、各记一次账；</li>
 * </ul>
 * 顺序上本类先跑（读入即在预算内），压缩谱系后跑（按占比兜底）。二者都不做摘要
 * （摘要留给 L2）。
 *
 * <h2>三条硬约束</h2>
 * <ol>
 * <li><b>按 turn 整轮淘汰</b>：切口永远落在 {@code UserMessage} 上，{@code tool_call} ↔
 * {@code tool_result} 配对不得被拆散（上游 400 的经典成因）；最后一轮一刀不剪。压缩摘要
 * （{@link RunMemoryMerge#isCompactionDigest}）钉在窗口头部：<b>不计 turn / 条数，但计 token 预算</b>；</li>
 * <li><b>条数下限不击穿</b>：预算再紧也不淘汰到 {@code min-messages} 以下 —— 预算把窗口压到
 * "只剩最后一轮"是失忆，不是省 token；淘汰到下限仍越线就<b>如实上报</b>
 * （{@link Plan#stillOverBudget()}），交给压缩谱系与上游，绝不静默继续砍；</li>
 * <li><b>不动消息内容</b>：本类不替换文本（工具结果清除归 {@link ContextCompactor} 与轮内预算的
 * 各自入口），因此窗口结果始终是"原文或已清除的原文"，不存在第三种形态。</li>
 * </ol>
 *
 * <p><b>预算口径 = 历史口径</b>：{@link ContextEstimator#estimateMessages} 跳过 {@code SYSTEM}
 * （人设 + 工作区快照在装配点单列），所以本类的 token 预算也只量 {@code SYSTEM} 之后的 body；
 * 不把不可裁剪的 SYSTEM 计进预算，否则固定前缀会让窗口永久呈现 over-budget。
 *
 * <h2>纯函数</h2>
 * 本类不写任何存储：{@link #plan} 只算"该长什么样"，写回由调用方决定（首轮写回 {@code ChatMemory}
 * 是必须的 —— 官方 advisor 从记忆里读历史，不写回就等于"快照是短的、模型看到的是长的"）。
 * 同一个输入永远得到同一个输出，故窗口淘汰<b>不落库、不归档</b>（区别于压缩：压缩改写内容，
 * 必须归档原文）。
 */
public final class MemoryWindow {

    /**
     * 未越预算（含"预算与条数上限都关闭"）。
     */
    public static final String REASON_UNDER_BUDGET = "under_budget";

    /**
     * 越预算/越条数，但没有可动的东西（首段即最后一轮 / 全是受保护项）。
     */
    public static final String REASON_NOTHING_TO_TRIM = "nothing_to_trim";

    /**
     * 按 turn 整轮淘汰了最旧的若干轮。
     */
    public static final String REASON_TURN_TRIM = "turn_trim";

    /**
     * 窗口预算。
     *
     * @param tokenBudget     历史 token 预算（{@code 0} = 关闭，只按条数；负值启动期即失败，见
     *                        {@code AiProperties#verifyMemory}）
     * @param minMessages     条数下限（预算淘汰不得击穿它）
     * @param maxMessages     条数上限（{@code <=0} = 不限；与官方窗口同一个数）
     * @param keepToolResults <b>本类已不再使用</b>（B1：工具结果清理的唯一 mutator 是
     *                        {@link ContextCompactor}）；字段保留只为装配签名稳定，pin 窗口由
     *                        {@code app.ai.context.keep-tool-pairs} 在 L1 处读取
     */
    public record Budget(int tokenBudget, int minMessages, int maxMessages, int keepToolResults) {

        /**
         * 从配置装配（唯一取数点：{@code app.ai.memory.*} + {@code app.ai.context.keep-tool-pairs}）。
         */
        public static Budget from(AiProperties properties) {
            AiProperties.Memory memory = properties.getMemory();
            AiProperties.Context context = properties.getContext();
            int keep = context == null ? 5 : context.getKeepToolPairs();
            return new Budget(memory.getTokenBudget(), memory.getMinMessages(), memory.getMaxMessages(), keep);
        }

    }

    /**
     * 一次窗口规划。
     *
     * @param messages        规划后的历史（{@link #changed()} 为 false 时与入参同引用）
     * @param beforeTokens    规划前历史估算
     * @param afterTokens     规划后历史估算
     * @param beforeCount     规划前消息条数
     * @param afterCount      规划后消息条数
     * @param droppedTurns    被整轮淘汰的轮数
     * @param stillOverBudget 淘汰到下限后仍越预算（调用方据此给 {@link ContextCompactor} 传
     *                        {@code l1Due}；L1 执行与记账只发生在那一个 mutator 里）
     * @param reason          执行/跳过原因（见本类常量）
     */
    public record Plan(List<Message> messages, int beforeTokens, int afterTokens, int beforeCount, int afterCount,
                       int droppedTurns, boolean stillOverBudget, String reason) {

        public boolean changed() {
            return this.droppedTurns > 0;
        }

        /**
         * 对外载荷（续跑响应体 / 事件同一份键）。
         */
        public Map<String, Object> summary() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("before", this.beforeCount);
            body.put("after", this.afterCount);
            body.put("tokensBefore", this.beforeTokens);
            body.put("tokensAfter", this.afterTokens);
            body.put("droppedTurns", this.droppedTurns);
            body.put("stillOverBudget", this.stillOverBudget);
            body.put("reason", this.reason);
            return body;
        }

    }

    private MemoryWindow() {
    }

    /**
     * 规划一次窗口裁剪（<b>纯函数</b>：不写任何存储，调用方负责写回/记账）。
     *
     * @param messages             当前历史（原消息对象不被修改）
     * @param budget               窗口预算（null = 缺省配置，防御性）
     * @param protectedToolCallIds <b>已不由本类消费</b>（B1：HITL 保护在 L1 的唯一 mutator 处执行）；
     *                             保留参数只为调用点签名稳定
     */
    public static Plan plan(List<Message> messages, Budget budget, Set<String> protectedToolCallIds) {
        return plan(messages, budget, protectedToolCallIds, Set.of());
    }

    public static Plan plan(List<Message> messages, Budget budget, Set<String> protectedToolCallIds,
                            Set<String> protectedRunIds) {
        List<Message> original = ObjectUtils.getIfNull(messages, List.of());
        int beforeTokens = ContextEstimator.estimateMessages(original);
        int beforeCount = CollectionUtils.size(original);
        if (CollectionUtils.isEmpty(original)) {
            return new Plan(original, 0, 0, 0, 0, 0, false, REASON_NOTHING_TO_TRIM);
        }
        Budget config = ObjectUtils.getIfNull(budget, () -> new Budget(0, 1, 0, 5));
        boolean overBudget = config.tokenBudget() > 0 && beforeTokens > config.tokenBudget();
        // 摘要不计条数：早退判据必须先排除摘要，否则"1 摘要 + maxMessages 条正文"会误入裁剪。
        boolean overCount = config.maxMessages() > 0 && nonDigestCount(original) > config.maxMessages();
        if (!overBudget && !overCount) {
            return new Plan(original, beforeTokens, beforeTokens, beforeCount, beforeCount, 0, false,
                    REASON_UNDER_BUDGET);
        }
        // 续跑保 system 批：SYSTEM 不是可裁剪历史 —— 只对系统段之后的 body 做淘汰，
        // 最后原样复位到最前。预算只量 body（ContextEstimator#estimateMessages 跳过 SYSTEM）。
        List<Message> system = SystemMessages.leading(original);
        List<Message> body = SystemMessages.body(original);

        // 压缩摘要钉在窗口头部：不参与 turn 淘汰（不计 turn / maxMessages），但 token 预算照常计量。
        // 摘要自身超预算时只保留并如实上报 stillOverBudget，由既有 L1/L3 与 CONTEXT_OVERFLOW 收口。
        List<Message> digests = digestsOf(body);
        List<Message> current = withoutDigests(body);

        // ① 按 turn 整轮淘汰最旧（不击穿条数下限、不动最后一轮；摘要不参与计量与淘汰）
        int dropped = 0;
        if (config.tokenBudget() > 0 && ContextEstimator.estimateMessages(body) > config.tokenBudget()) {
            Drop drop = dropOldestTurns(current,
                    list -> ContextEstimator.estimateMessages(withDigests(digests, list)),
                    measure -> measure > config.tokenBudget(), Math.max(1, config.minMessages()), protectedRunIds);
            current = drop.messages();
            dropped += drop.turns();
        }

        // ② 条数上限（官方窗口的兜底仍在）：同样按 turn 整轮淘汰，摘要不计入条数
        if (config.maxMessages() > 0 && CollectionUtils.size(current) > config.maxMessages()) {
            Drop drop = dropOldestTurns(current, CollectionUtils::size, measure -> measure > config.maxMessages(), 1,
                    protectedRunIds);
            current = drop.messages();
            dropped += drop.turns();
        }

        List<Message> planned = SystemMessages.reattach(system, withDigests(digests, current));
        boolean stillOver = config.tokenBudget() > 0 && ContextEstimator.estimateMessages(planned) > config.tokenBudget();
        String reason = dropped > 0 ? REASON_TURN_TRIM : REASON_NOTHING_TO_TRIM;
        return new Plan(planned, beforeTokens, ContextEstimator.estimateMessages(planned), beforeCount,
                CollectionUtils.size(planned), dropped, stillOver, reason);
    }

    /**
     * 记一行 {@code event=memory_window}（只在真改动时发）。
     *
     * <p>与 {@code event=compaction} 同族但不同事件名：一个回答"读进来的历史为什么变短了"，
     * 一个回答"模型上下文占比到了哪一级"。合成一条会让排障时把"窗口本来就这么长"误读成
     * "压缩把历史吃掉了"。字段全是元数据（计数/原因/预算），不含任何正文。
     */
    public static void emit(String runId, String sessionId, Plan plan, Budget budget) {
        if (plan == null || !plan.changed()) {
            return;
        }
        int tokensBudget = budget == null ? 0 : budget.tokenBudget();
        AiTrace.eventOn(runId, sessionId, "memory_window", "reason", plan.reason(), "before", plan.beforeCount(),
                "after", plan.afterCount(), "tokensBefore", plan.beforeTokens(), "tokensAfter", plan.afterTokens(),
                "budget", tokensBudget, "droppedTurns", plan.droppedTurns(), "stillOver", plan.stillOverBudget());
    }

    /**
     * 从前往后整轮淘汰，直到"淘汰后已不再越线"或"再淘汰会击穿条数下限"或"只剩最后一轮"。
     *
     * <p>判据总是对<b>淘汰后的列表</b>重新度量（而不是从总量里做减法）：token 与条数是两个口径，
     * 减法式在"同一条消息被两次计量"时会漂移；重算一次的量级是窗口大小，代价可忽略。
     *
     * @param measure   度量函数（token 或条数）
     * @param stillOver 该度量的越线判据
     */
    private static Drop dropOldestTurns(List<Message> messages, ToIntFunction<List<Message>> measure,
                                        IntPredicate stillOver, int floorMessages, Set<String> protectedRunIds) {
        List<ConversationTurns.Segment> segments = ConversationTurns.split(messages);
        if (CollectionUtils.size(segments) <= 1) {
            return new Drop(messages, 0);
        }
        Set<String> activeRuns = ObjectUtils.getIfNull(protectedRunIds, Set.of());
        int cut = 0;
        while (cut < CollectionUtils.size(segments) - 1) {
            ConversationTurns.Segment next = segments.get(cut);
            if (ConversationTurns.containsRun(messages, next, activeRuns)) {
                break;
            }
            int kept = CollectionUtils.size(messages) - next.startIndex() - next.size();
            if (kept < floorMessages) {
                break;
            }
            cut++;
            int from = segments.get(cut).startIndex();
            if (!stillOver.test(measure.applyAsInt(messages.subList(from, CollectionUtils.size(messages))))) {
                break;
            }
        }
        if (cut == 0) {
            return new Drop(messages, 0);
        }
        int from = segments.get(cut).startIndex();
        return new Drop(new ArrayList<>(messages.subList(from, CollectionUtils.size(messages))), cut);
    }

    /**
     * 压缩摘要（L2 合成前缀）：钉在窗口头部，不属于任何 turn，也不参与条数/turn 计数。
     */
    private static List<Message> digestsOf(List<Message> messages) {
        List<Message> digests = new ArrayList<>();
        for (Message message : messages) {
            if (RunMemoryMerge.isCompactionDigest(message)) {
                digests.add(message);
            }
        }
        return digests;
    }

    private static List<Message> withoutDigests(List<Message> messages) {
        List<Message> rest = new ArrayList<>(CollectionUtils.size(messages));
        for (Message message : messages) {
            if (!RunMemoryMerge.isCompactionDigest(message)) {
                rest.add(message);
            }
        }
        return rest;
    }

    private static int nonDigestCount(List<Message> messages) {
        int count = 0;
        for (Message message : messages) {
            if (!RunMemoryMerge.isCompactionDigest(message)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 摘要复位到最前（原列表无摘要时返回同一引用，保持"未改动"的引用语义）。
     */
    private static List<Message> withDigests(List<Message> digests, List<Message> messages) {
        if (CollectionUtils.isEmpty(digests)) {
            return messages;
        }
        List<Message> combined = new ArrayList<>(CollectionUtils.size(digests) + CollectionUtils.size(messages));
        combined.addAll(digests);
        combined.addAll(messages);
        return combined;
    }

    private record Drop(List<Message> messages, int turns) {
    }

}
