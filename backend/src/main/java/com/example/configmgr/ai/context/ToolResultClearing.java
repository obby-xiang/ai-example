package com.example.configmgr.ai.context;

import com.example.configmgr.ai.memory.RunMemoryMerge;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L1 工具结果清除（压缩谱系最轻一级；设计稿 §3.5）。
 *
 * <h2>为什么最轻一级先做</h2>
 * 工具结果通常占上下文的最大一块（一次 {@code list_*} 就能吃掉 8000 字符），而它对"下一步做什么"
 * 的价值随轮次快速衰减 —— 清掉它省的是最大的一块，改写的却是最小的一段（不动前缀、不动配对骨架）。
 *
 * <h2>四条硬约束</h2>
 * <ol>
 * <li><b>不删消息、不改 id</b>：只把 {@code responseData} 换成占位符。消息条数不变 ⇒ 构造上不可能
 * 出现"assistant(tool_calls) 没有对应 tool 响应"的孤儿对（上游 400 的经典成因）；</li>
 * <li><b>不动 {@code assistant(tool_calls)}</b>：配对骨架原样保留；</li>
 * <li><b>最近 {@code keep-tool-pairs} 对不清理</b>（默认 5）：模型当下最可能要复用的就是这几对；</li>
 * <li><b>未决 HITL 条目的工具结果不清理</b>：挂起期间用户还要在卡片上决策，清掉结果会让"批的是
 * 什么"无从复核（P3 的可执行投影）。</li>
 * </ol>
 *
 * <h2>原文不丢</h2>
 * 工具结果原文仍在台账里（{@code ai:ledger:<runId>} 本就是全文，见 {@code RunStore#appendLedger}），
 * 占位符是<b>固定中性串</b>（B5）：不写工具名、token 估算或 {@code toolCallId} —— 这些技术标识
 * 对模型没有额外信息量，落在用户面还会暴露内部键。原文仍可从台账/归档回取。
 * 占位符<b>刻意不复用</b>
 * {@code ToolResultLimiter.TRUNCATION_MARKER}：那个标记的语义是"上游结果过长被截断"，
 * 复用会让 {@code ToolResultLimiter#isTruncated} 把"已清理"误判成"被截断"。
 */
public final class ToolResultClearing {

    /**
     * 占位符正文（模型面/用户面同一份中性文案；不含工具名、token 估算或 toolCallId）。
     */
    public static final String PLACEHOLDER_TEXT = "[较早的工具结果已清理]";

    /**
     * 占位符前缀（= 中性正文；幂等判据：已清除的一条不再重复清除/重复计费）。
     */
    public static final String PLACEHOLDER_PREFIX = PLACEHOLDER_TEXT;

    /**
     * 一对被清除的工具结果。
     *
     * @param toolCallId 调用 id（回取原文的键）
     * @param name       工具名（人读）
     * @param tokens     被清掉的原文本估算
     */
    public record Cleared(String toolCallId, String name, int tokens) {
    }

    /**
     * 清除方案。
     *
     * @param messages    清后的消息列表（{@link #changed()} 为 false 时与原列表同引用）
     * @param cleared     被清除的条目（按"最旧优先"）
     * @param savedTokens 省下的估算 token（原文本 − 占位符）
     */
    public record Plan(List<Message> messages, List<Cleared> cleared, int savedTokens) {

        public boolean changed() {
            return CollectionUtils.isNotEmpty(this.cleared);
        }

        public List<String> clearedIds() {
            return this.cleared.stream().map(Cleared::toolCallId).toList();
        }
    }

    private ToolResultClearing() {
    }

    /**
     * 规划一次 L1 清除（<b>纯函数</b>：不写任何存储，调用方负责归档/写回）。
     *
     * @param messages             当前历史（原消息对象不被修改）
     * @param keepToolPairs        最近多少对被 pin（{@code <=0} 表示不 pin）
     * @param protectedToolCallIds 未决 HITL 条目的 toolCallId（永不清除；可为 null）
     */
    public static Plan plan(List<Message> messages, int keepToolPairs, Set<String> protectedToolCallIds) {
        return plan(messages, keepToolPairs, protectedToolCallIds, Set.of());
    }

    /**
     * 规划一次 L1 清除（带<b>活跃 run 保护</b>；B1）。
     *
     * <p>
     * 工具结果被清掉后原文只能从台账回取，而<b>别的活跃 run</b> 可能还没收尾、正需要这条结果继续
     * 同一轮工具回环 —— 清掉它等于让另一轮"读到的现场"和它自己写下的不一样。故这些 run 的
     * 工具结果一律跳过（只清"已经结束的轮"与当前轮的结果）。
     *
     * @param protectedRunIds 受保护的 run（调用方传入<b>除本轮之外</b>的活跃 run；可为 null）
     */
    public static Plan plan(List<Message> messages, int keepToolPairs, Set<String> protectedToolCallIds,
                            Set<String> protectedRunIds) {
        if (CollectionUtils.isEmpty(messages)) {
            return new Plan(ObjectUtils.getIfNull(messages, List.of()), List.of(), 0);
        }
        List<Slot> slots = collectSlots(messages);
        if (CollectionUtils.isEmpty(slots)) {
            return new Plan(messages, List.of(), 0);
        }
        ClearingPlan clearing = planClearing(messages, slots, keepToolPairs, protectedToolCallIds, protectedRunIds);
        if (CollectionUtils.isEmpty(clearing.cleared())) {
            return new Plan(messages, List.of(), 0);
        }
        List<Message> out = applyClearing(messages, clearing.replacements());
        // 逐条已按 max(0) 累计（占位符可能比原结果还长）；这里再显式钳一次总量，
        // 保证 Plan 的契约"省下的量 ∈ [0, 原文量]"在改实现时不会破（判据值按它递推，负数会倒扣）。
        return new Plan(out, List.copyOf(clearing.cleared()), Math.max(0, clearing.savedTokens()));
    }

    private static List<Slot> collectSlots(List<Message> messages) {
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < CollectionUtils.size(messages); i++) {
            Message message = messages.get(i);
            if (!(message instanceof ToolResponseMessage toolResponse)) {
                continue;
            }
            List<ToolResponseMessage.ToolResponse> responses = toolResponse.getResponses();
            for (int j = 0; j < CollectionUtils.size(responses); j++) {
                ToolResponseMessage.ToolResponse response = responses.get(j);
                slots.add(new Slot(i, j, response.id(), response.name(), response.responseData()));
            }
        }
        return slots;
    }

    private static ClearingPlan planClearing(List<Message> messages, List<Slot> slots, int keepToolPairs,
                                             Set<String> protectedToolCallIds, Set<String> protectedRunIds) {
        Set<String> protectedIds = ObjectUtils.getIfNull(protectedToolCallIds, Set.of());
        Set<String> protectedRuns = ObjectUtils.getIfNull(protectedRunIds, Set.of());
        // pin 窗口 = 最后 keepToolPairs 条（按"工具结果条数"数对，与 keep-tool-pairs 的键名一致）
        int pinnedFrom = keepToolPairs <= 0 ? CollectionUtils.size(slots)
                : Math.max(0, CollectionUtils.size(slots) - keepToolPairs);
        List<Cleared> cleared = new ArrayList<>();
        Map<Integer, Map<Integer, String>> replacements = new HashMap<>();
        int savedTokens = 0;
        for (int index = 0; index < pinnedFrom; index++) {
            Slot slot = slots.get(index);
            if (slot.toolCallId() != null && protectedIds.contains(slot.toolCallId())) {
                continue;
            }
            if (CollectionUtils.isNotEmpty(protectedRuns) && isInProtectedRun(messages.get(slot.messageIndex()), protectedRuns)) {
                continue;
            }
            if (isAlreadyCleared(slot.data())) {
                continue;
            }
            int tokens = ContextEstimator.estimate(slot.data());
            String placeholder = placeholder(slot.name(), tokens, slot.toolCallId());
            replacements.computeIfAbsent(slot.messageIndex(), key -> new HashMap<>()).put(slot.responseIndex(),
                    placeholder);
            cleared.add(new Cleared(slot.toolCallId(), slot.name(), tokens));
            savedTokens += Math.max(0, tokens - ContextEstimator.estimate(placeholder));
        }
        return new ClearingPlan(cleared, replacements, savedTokens);
    }

    private static List<Message> applyClearing(List<Message> messages, Map<Integer, Map<Integer, String>> replacements) {
        List<Message> out = new ArrayList<>(CollectionUtils.size(messages));
        for (int i = 0; i < CollectionUtils.size(messages); i++) {
            Map<Integer, String> patch = replacements.get(i);
            if (patch == null) {
                out.add(messages.get(i));
                continue;
            }
            out.add(rebuild((ToolResponseMessage) messages.get(i), patch));
        }
        return out;
    }

    private record ClearingPlan(List<Cleared> cleared, Map<Integer, Map<Integer, String>> replacements,
                                int savedTokens) {
    }

    /**
     * 该消息是否属于受保护的 run（metadata.runId 命中；无 runId 的消息不保护）。
     */
    private static boolean isInProtectedRun(Message message, Set<String> protectedRuns) {
        if (message == null || message.getMetadata() == null) {
            return false;
        }
        Object runId = message.getMetadata().get(RunMemoryMerge.RUN_ID_KEY);
        return runId != null && protectedRuns.contains(String.valueOf(runId));
    }

    /**
     * 是否已是占位符（幂等判据：只认当前唯一占位符）。
     */
    public static boolean isAlreadyCleared(String data) {
        return data != null && Strings.CS.startsWith(data, PLACEHOLDER_PREFIX);
    }

    /**
     * 占位符正文（固定中性串：不含工具名、token 估算、toolCallId 等技术标识）。
     *
     * <p>参数保留仅为既有调用点签名；正文不使用它们。
     */
    public static String placeholder(String name, int tokens, String toolCallId) {
        return PLACEHOLDER_TEXT;
    }

    private static ToolResponseMessage rebuild(ToolResponseMessage original, Map<Integer, String> patch) {
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(original.getResponses());
        for (Map.Entry<Integer, String> entry : patch.entrySet()) {
            ToolResponseMessage.ToolResponse existing = responses.get(entry.getKey());
            responses.set(entry.getKey(),
                    new ToolResponseMessage.ToolResponse(existing.id(), existing.name(), entry.getValue()));
        }
        ToolResponseMessage.Builder builder = ToolResponseMessage.builder().responses(responses);
        if (MapUtils.isNotEmpty(original.getMetadata())) {
            builder.metadata(original.getMetadata());
        }
        return builder.build();
    }

    private record Slot(int messageIndex, int responseIndex, String toolCallId, String name, String data) {
    }

}
