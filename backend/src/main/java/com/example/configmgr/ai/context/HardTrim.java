package com.example.configmgr.ai.context;

import com.example.configmgr.ai.memory.RunMemoryMerge;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * L3 硬截断兜底（设计稿 §3.5"按 Turn 丢最旧"）。
 *
 * <h2>与 L2 的分工</h2>
 * L2 用摘要"换掉"旧轮（信息还在，只是变短）；L3 是<b>最后一道</b>：摘要不可用或摘要后仍越 95% 线时，
 * 按 Turn 整轮丢弃最旧的非 pin 段。<b>丢完仍超就照发请求</b>，让上游如实报错（映射
 * {@code CONTEXT_OVERFLOW}）—— 绝不静默截断：静默截断会让"模型看到的"和"留下的"两套历史分叉。
 *
 * <h2>安全边界</h2>
 * <ul>
 * <li>单位是 Turn：切口永远落在 {@code UserMessage} 上，配对骨架不会被拆开；压缩摘要
 * （{@link RunMemoryMerge#isCompactionDigest}）钉在头部、不计 turn 数，也永不被 L3 丢弃；</li>
 * <li>pin 集（最近 {@code keep-recent-turns} 轮 + 最后一段 + 未决 HITL 所在轮）一刀不剪；</li>
 * <li>单次调用一次到位（丢到 pin 下限即停），不做循环重试 —— 循环在"pin 集本身就超限"时
 * 会空转成死循环。</li>
 * </ul>
 */
public final class HardTrim {

    /**
     * 硬截断事件原因（帧/台账/日志同一字符串）。
     */
    public static final String REASON_HARD_TRIM = "l3_hard_trim";

    /**
     * 无可丢弃的 Turn（pin 集已覆盖全部）。
     */
    public static final String REASON_NOTHING_TO_TRIM = "nothing_to_trim";

    /**
     * 截断方案（{@code changed=false} ⇒ 消息同引用）。
     */
    public record Plan(List<Message> messages, int droppedTurns, int lostTokens, String reason) {

        public boolean changed() {
            return this.droppedTurns > 0;
        }

    }

    private HardTrim() {
    }

    /**
     * 规划一次 L3 截断（<b>纯函数</b>：不写任何存储）。
     *
     * @param messages             当前历史（原消息对象不被修改）
     * @param keepRecentTurns      最近多少轮逐字保留（P4）
     * @param protectedToolCallIds 未决 HITL 条目的 toolCallId（所在 Turn 一刀不剪；可为 null）
     */
    public static Plan plan(List<Message> messages, int keepRecentTurns, Set<String> protectedToolCallIds) {
        return plan(messages, keepRecentTurns, protectedToolCallIds, Set.of());
    }

    public static Plan plan(List<Message> messages, int keepRecentTurns, Set<String> protectedToolCallIds,
                            Set<String> protectedRunIds) {
        if (CollectionUtils.isEmpty(messages)) {
            return new Plan(ObjectUtils.getIfNull(messages, List.of()), 0, 0, REASON_NOTHING_TO_TRIM);
        }
        // 续跑保 system 批：SYSTEM 前缀不参与硬截断（它不是 turn，丢了模型就没人设/工作区约束）。
        List<Message> system = SystemMessages.leading(messages);
        List<Message> body = SystemMessages.body(messages);
        if (CollectionUtils.isEmpty(body)) {
            return new Plan(messages, 0, 0, REASON_NOTHING_TO_TRIM);
        }
        // 压缩摘要钉在头部：不属于任何 turn，不参与 pin 计数，也永不被 L3 丢弃。
        List<Message> digests = digestsOf(body);
        List<Message> trimmable = withoutDigests(body);
        if (CollectionUtils.isEmpty(trimmable)) {
            return new Plan(messages, 0, 0, REASON_NOTHING_TO_TRIM);
        }
        List<ConversationTurns.Segment> segments = ConversationTurns.split(trimmable);
        int cut = ConversationTurns.firstPinnedTurn(trimmable, segments, keepRecentTurns, protectedToolCallIds,
                protectedRunIds);
        if (cut <= 0) {
            return new Plan(messages, 0, 0, REASON_NOTHING_TO_TRIM);
        }
        int cutIndex = segments.get(cut).startIndex();
        List<Message> dropped = trimmable.subList(0, cutIndex);
        List<Message> kept = new ArrayList<>(SystemMessages.reattach(system,
                withDigests(digests, trimmable.subList(cutIndex, CollectionUtils.size(trimmable)))));
        return new Plan(kept, cut, ContextEstimator.estimateMessages(dropped), REASON_HARD_TRIM);
    }

    /**
     * 压缩摘要（L2 合成前缀）：钉在窗口头部，不属于任何 turn。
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

    private static List<Message> withDigests(List<Message> digests, List<Message> messages) {
        if (CollectionUtils.isEmpty(digests)) {
            return messages;
        }
        List<Message> combined = new ArrayList<>(CollectionUtils.size(digests) + CollectionUtils.size(messages));
        combined.addAll(digests);
        combined.addAll(messages);
        return combined;
    }

}
