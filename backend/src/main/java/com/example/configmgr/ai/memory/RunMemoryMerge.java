package com.example.configmgr.ai.memory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

/**
 * 会话记忆窗口的<b>按轮有序合并</b>（纯函数：同一输入永远得到同一个窗口）。
 *
 * <h2>窗口的形状</h2>
 * 窗口 = 若干<b>run 块</b>，每个块的成员是带同一个 {@code metadata.runId} 的消息；块间按
 * {@code metadata.turnStartedAtMs}（本轮起点，续跑不漂移）升序，同毫秒按 {@code runId} 定序 ——
 * 于是"谁先提交"不影响最终顺序，A 收敛两次、B 收敛一次也只会得到同一个窗口。
 *
 * <h2>写入语义</h2>
 * <ul>
 * <li><b>替换本块</b>（{@code replaceRunBlock=true}，轮末收敛/压缩写回）：本 run 的块整块换成
 *     本轮历史；<b>别的 run 的块原样保留</b>（以当前窗口为准 —— 手里那份旧副本不得截断它）；</li>
 * <li><b>追加到本块</b>（{@code replaceRunBlock=false}，记忆 advisor 的 before/after）：增量接在
 *     本 run 块尾；</li>
 * <li><b>无归属</b>的消息不属于任何一轮：本类<b>不</b>收养、也<b>不</b>合并它们
 *     （当前协议下每个写者都先盖章；窗口里的无归属非摘要消息直接跳过）；</li>
 * <li><b>压缩摘要（L2 的合成前缀）单独成块、永远排在最前且按 atMs 单调</b>：它不是任何一轮的消息，
 *     替换写或追加写都<b>不许</b>把它收养进某个 run 的块。较新的摘要可以整体替换前缀块；
 *     没带摘要或摘要较旧时保留当前前缀，避免迟到写回滚折叠范围；</li>
 * <li>历史里带着<b>别的 run</b> 的旧副本时直接忽略：它们的权威版本在窗口里由它们自己的写者维护；
 *     <b>唯一例外是 L1 占位符</b> —— 工具结果"已清除"是<b>会话级单调事实</b>，current 与 incoming
 *     任一侧的占位符都覆盖另一侧原文（包括本 run 块被替换时）。原文仍可从工具台账/归档回取，
 *     因此这是"只减不增"的无损动作，不构成对并发写者内容的覆盖；</li>
 * </ul>
 *
 * <h2>裁剪</h2>
 * 合并后再按 {@code maxMessages} 裁：压缩摘要（L2 合成前缀）<b>钉住且不计入条数</b>；其余消息只从头部丢，
 * 切口优先对齐到后续第一个 {@code USER}（不落在轮中间）。没有后续 {@code USER} 时退回
 * "向后跳过 {@code TOOL}"的配对安全位置；若仍会出空窗、孤儿 {@code TOOL} 或拆配对，则<b>不裁</b>
 * （窗口如实超过 {@code maxMessages}，交由上层预算/上游报错）。活跃 run 的 pin 优先于条数上限。
 */
@Slf4j
public final class RunMemoryMerge {

    /**
     * 消息 metadata 里的轮次归属键。
     */
    public static final String RUN_ID_KEY = "runId";

    /**
     * 消息 metadata 里的本轮起点键。
     */
    public static final String TURN_STARTED_AT_KEY = "turnStartedAtMs";

    /**
     * 压缩摘要的 metadata 标记键（与 {@code ContextEstimator#COMPACTED_KEY} 同值）。
     *
     * <p>刻意不在 {@code ai.memory} 里引 {@code ai.context} 的类：摘要的<b>生产者</b>在 context 包，
     * 这里只认一个稳定的 metadata 键（有一条单测断言两处取值一致，改名会立刻红）。
     */
    public static final String COMPACTED_KEY = "compacted";

    /**
     * L1 工具结果占位符前缀（与 {@code ToolResultClearing#PLACEHOLDER_PREFIX} 同值；单测钉住）。
     *
     * <p>清除是<b>会话级单调事实</b>：占位符一旦落下，任何写者都不许把同一条结果还原成原文 ——
     * 轮内的工具预算清除只改"本轮请求"的历史副本，被清的多是别的 run 的结果；若收敛时整块保留旧块，
     * 清除就永远丢（窗口原文还在、下一轮再清一次、L3 永远"清一下就够了"，谱系停在 L2）。
     */
    public static final String CLEARED_TOOL_RESULT_PREFIX = "[较早的工具结果已清理；当前内容不代表原始结果全文]";

    /**
     * 旧版占位符前缀：历史/快照里的旧占位符仍须识别为已清除。
     */
    private static final String LEGACY_CLEARED_TOOL_RESULT_PREFIX = "[较早的工具结果已清理]";

    /**
     * 占位符命中即"已清除"（会话级单调事实）。
     */
    private static boolean isClearedPlaceholder(String data) {
        return data != null && (data.startsWith(CLEARED_TOOL_RESULT_PREFIX)
                || data.startsWith(LEGACY_CLEARED_TOOL_RESULT_PREFIX));
    }

    private RunMemoryMerge() {
    }

    /**
     * 是否是压缩摘要（L2 写下的合成前缀消息）。
     */
    public static boolean isCompactionDigest(Message message) {
        if (message == null || message.getMetadata() == null) {
            return false;
        }
        Object flag = message.getMetadata().get(COMPACTED_KEY);
        return BooleanUtils.isTrue(flag instanceof Boolean value ? value : null)
                || Strings.CI.equals("true", String.valueOf(flag));
    }

    private static List<Message> selectDigests(List<Message> incoming, List<Message> current, boolean replacePrefix) {
        if (!replacePrefix) {
            return current;
        }
        if (current.isEmpty() || latestDigestAt(incoming) > latestDigestAt(current)) {
            return incoming;
        }
        return current;
    }

    private static long latestDigestAt(List<Message> digests) {
        long latest = 0L;
        for (Message digest : digests) {
            Long value = com.example.configmgr.common.jackson.JsonValues.longValue(digest.getMetadata().get("atMs"));
            if (value != null) {
                latest = Math.max(latest, value);
            }
        }
        return latest;
    }

    /**
     * 消息所属的 run（无归属 = {@code null}）。
     */
    public static String runIdOf(Message message) {
        Map<String, Object> metadata = message == null ? null : message.getMetadata();
        Object value = metadata == null ? null : metadata.get(RUN_ID_KEY);
        return value instanceof String text && StringUtils.isNotBlank(text) ? text : null;
    }

    /**
     * 消息携带的本轮起点（缺省 0）。
     */
    public static long turnStartedAtOf(Message message) {
        Map<String, Object> metadata = message == null ? null : message.getMetadata();
        Object value = metadata == null ? null : metadata.get(TURN_STARTED_AT_KEY);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ex) {
                log.warn("Ignoring non-numeric memory turn timestamp", ex);
                return 0L;
            }
        }
        return 0L;
    }

    /**
     * 给还没有归属的消息盖上本轮标记（{@code runId}+{@code turnStartedAtMs}）。
     *
     * <p>已经带 {@code runId} 的消息<b>原样返回</b>：归属一旦落库就不再改写（跨轮携带的历史消息
     * 仍属于它原来那一轮），否则"谁最后写谁拥有全部历史"，块划分就失去意义。
     */
    public static Message stamp(Message message, MemoryTurn turn) {
        // 压缩摘要是"整个会话的前缀"，不属于任何一轮：盖章会把它带进本轮的块（位置随之漂到中间）。
        if (message == null || turn == null || runIdOf(message) != null || isCompactionDigest(message)) {
            return message;
        }
        Map<String, Object> metadata = new LinkedHashMap<>(
                ObjectUtils.getIfNull(message.getMetadata(), Map.<String, Object>of()));
        metadata.put(RUN_ID_KEY, turn.runId());
        metadata.put(TURN_STARTED_AT_KEY, turn.turnStartedAtMs());
        return rebuild(message, metadata);
    }

    /**
     * 合并窗口。
     *
     * @param current         当前窗口（redis 里那一份）
     * @param incoming        本 run 的历史（替换）或增量（追加）
     * @param turn            本轮归属
     * @param replaceRunBlock {@code true} = 替换本 run 的块；{@code false} = 追加
     * @param maxMessages     合并后<b>非摘要</b>消息的条数上限（摘要不计入；{@code <=0} = 不限）
     */
    public static List<Message> merge(List<Message> current, List<Message> incoming, MemoryTurn turn,
                                      boolean replaceRunBlock, int maxMessages) {
        return merge(current, incoming, turn, replaceRunBlock, maxMessages,
                Optional.of(new PinnedRunIds(Set.of())));
    }

    public static List<Message> merge(List<Message> current, List<Message> incoming, MemoryTurn turn,
                                      boolean replaceRunBlock, int maxMessages, Set<String> pinnedRunIds) {
        return merge(current, incoming, turn, replaceRunBlock, maxMessages, pinnedRunIds == null
                ? Optional.empty() : Optional.of(new PinnedRunIds(pinnedRunIds)));
    }

    public static List<Message> merge(List<Message> current, List<Message> incoming, MemoryTurn turn,
                                      boolean replaceRunBlock, int maxMessages, Optional<PinnedRunIds> pinnedRunIds) {
        if (turn == null) {
            throw new IllegalArgumentException("Memory merge requires the current runId; unowned messages must not be adopted");
        }
        Objects.requireNonNull(pinnedRunIds, "pinnedRunIds must not be null");
        MemoryTurn owner = turn;
        Partition partition = partitionIncoming(incoming);
        BlockState state = collectBlocks(current, partition, owner);
        appendOwnBlock(state, partition.body(), owner, replaceRunBlock);
        return mergeOrderedBlocks(state.kept(), current, partition.body(), maxMessages, pinnedRunIds);
    }

    /**
     * 活跃 run 集合（用于窗口裁剪时钉住这些 run 的消息）。
     *
     * <p>存在性由外层 {@link Optional} 承载：{@code empty} = 活跃 run 查询失败（本次跳过裁剪）；
     * {@code present} 内的集合永远非 null，空集表示“确认没有活跃 run，正常裁剪”。
     */
    public record PinnedRunIds(Set<String> runIds) {

        public PinnedRunIds {
            runIds = Collections.unmodifiableSet(new HashSet<>(
                    Objects.requireNonNull(runIds, "runIds must not be null")));
        }
    }

    private static Partition partitionIncoming(List<Message> incoming) {
        List<Message> prefix = new ArrayList<>();
        List<Message> body = new ArrayList<>();
        if (incoming != null) {
            for (Message message : incoming) {
                if (message == null) {
                    continue;
                }
                if (isCompactionDigest(message)) {
                    prefix.add(message);
                } else {
                    body.add(message);
                }
            }
        }
        return new Partition(prefix, body);
    }

    private static BlockState collectBlocks(List<Message> current, Partition partition, MemoryTurn owner) {
        List<Message> currentDigests = new ArrayList<>();
        if (current != null) {
            for (Message message : current) {
                if (message != null && isCompactionDigest(message)) {
                    currentDigests.add(message);
                }
            }
        }
        Map<String, Block> kept = new LinkedHashMap<>();
        Block existingOwn = null;
        for (Block block : blocksOf(current)) {
            if (block.runId.equals(owner.runId())) {
                existingOwn = block;
            } else {
                kept.put(block.runId, block);
            }
        }
        // 摘要：本轮带来新的 ⇒ 用它整体替换；没带 ⇒ 保留窗口里那份（迟到的旧轮历史可能没有摘要，
        // 丢了等于把已折叠的旧轮凭空抹掉）。
        List<Message> unowned = new ArrayList<>(selectDigests(partition.prefix(), currentDigests,
                CollectionUtils.isNotEmpty(partition.prefix())));
        if (CollectionUtils.isNotEmpty(unowned)) {
            kept.put(UNOWNED, new Block(null, 0L, unowned));
        }
        return new BlockState(kept, existingOwn);
    }

    private static void appendOwnBlock(BlockState state, List<Message> body, MemoryTurn owner, boolean replaceRunBlock) {
        List<Message> own = new ArrayList<>();
        if (!replaceRunBlock && state.existingOwn() != null) {
            own.addAll(state.existingOwn().messages);
        }
        for (Message message : body) {
            String messageOwner = runIdOf(message);
            if (messageOwner != null && ObjectUtils.notEqual(messageOwner, owner.runId())) {
                continue;
            }
            own.add(stamp(message, owner));
        }
        if (CollectionUtils.isNotEmpty(own)) {
            // 起点：块已存在 ⇒ 沿用（续跑不漂移）；块是新建的 ⇒ 用本轮起点。
            long startedAt = state.existingOwn() != null && state.existingOwn().turnStartedAtMs > 0L
                    ? state.existingOwn().turnStartedAtMs : owner.turnStartedAtMs();
            state.kept().put(owner.runId(), new Block(owner.runId(), startedAt, own));
        }
    }

    private static List<Message> mergeOrderedBlocks(Map<String, Block> kept, List<Message> current, List<Message> body,
                                                    int maxMessages, Optional<PinnedRunIds> pinnedRunIds) {
        List<Block> ordered = new ArrayList<>(kept.values());
        ordered.sort(Comparator.comparingLong((Block block) -> block.turnStartedAtMs)
                .thenComparing(block -> StringUtils.defaultString(block.runId)));
        // 清除单调：任一侧已清除的工具结果都不许被另一侧的原文盖回去（去重后窗口副本可能已被丢弃，
        // 所以两侧都要收集；incoming 侧后写、优先）。
        Map<String, String> clearedById = clearedToolResults(current);
        clearedById.putAll(clearedToolResults(body));
        List<Message> merged = new ArrayList<>();
        for (Block block : ordered) {
            for (Message message : block.messages) {
                merged.add(clearedCopy(message, clearedById));
            }
        }
        if (pinnedRunIds.isEmpty()) {
            return merged;
        }
        return trimKeepingToolPairs(merged, maxMessages, pinnedRunIds.get().runIds());
    }

    private record Partition(List<Message> prefix, List<Message> body) {
    }

    private record BlockState(Map<String, Block> kept, Block existingOwn) {
    }

    /**
     * 窗口裁剪：摘要钉住且不计条数；其余消息只从头部丢，切口优先对齐到后续第一个 {@code USER}。
     *
     * <p>没有后续 {@code USER} 时退回"跳过 {@code TOOL}"的安全位置；若该位置会造成空窗、孤儿
     * {@code TOOL} 或拆配对，则<b>原样返回</b> —— 宁可如实超过 {@code maxMessages}，也不返回上游
     * 必然 400 的窗口。
     */
    public static List<Message> trimKeepingToolPairs(List<Message> messages, int maxMessages) {
        return trimKeepingToolPairs(messages, maxMessages, Set.of());
    }

    public static List<Message> trimKeepingToolPairs(List<Message> messages, int maxMessages,
                                                     Set<String> pinnedRunIds) {
        if (pinnedRunIds == null || maxMessages <= 0 || messages.size() <= maxMessages) {
            return messages;
        }
        List<Message> digests = new ArrayList<>();
        List<Message> body = new ArrayList<>(messages.size());
        for (Message message : messages) {
            if (isCompactionDigest(message)) {
                digests.add(message);
            } else {
                body.add(message);
            }
        }
        if (body.size() <= maxMessages) {
            return messages;
        }
        int drop = body.size() - maxMessages;
        int cut = 0;
        while (cut < body.size() && cut < drop) {
            if (isPinnedRun(body.get(cut), pinnedRunIds)) {
                break;
            }
            cut++;
        }
        int pinned = firstPinnedIndex(body, pinnedRunIds);
        int nextUser = firstUserAtOrAfter(body, cut);
        if (nextUser >= 0) {
            cut = nextUser;
        } else {
            while (cut < body.size() && body.get(cut).getMessageType() == MessageType.TOOL) {
                cut++;
            }
        }
        if (pinned >= 0 && cut > pinned) {
            cut = pinned;
        }
        if (cut <= 0 || cut >= body.size() || !hasKeptToolPairs(body, cut)) {
            return messages;
        }
        List<Message> trimmed = new ArrayList<>(digests.size() + body.size() - cut);
        trimmed.addAll(digests);
        trimmed.addAll(body.subList(cut, body.size()));
        return trimmed;
    }

    private static boolean isPinnedRun(Message message, Set<String> pinnedRunIds) {
        String runId = runIdOf(message);
        return runId != null && pinnedRunIds.contains(runId);
    }

    private static int firstPinnedIndex(List<Message> messages, Set<String> pinnedRunIds) {
        for (int index = 0; index < messages.size(); index++) {
            if (isPinnedRun(messages.get(index), pinnedRunIds)) {
                return index;
            }
        }
        return -1;
    }

    private static int firstUserAtOrAfter(List<Message> messages, int from) {
        for (int index = Math.max(0, from); index < messages.size(); index++) {
            if (messages.get(index).getMessageType() == MessageType.USER) {
                return index;
            }
        }
        return -1;
    }

    /**
     * 切口之后的窗口是否保持 tool 配对：每个保留的 tool 结果都必须有保留的 tool_call。
     */
    private static boolean hasKeptToolPairs(List<Message> messages, int from) {
        Set<String> calls = new HashSet<>();
        for (int index = from; index < messages.size(); index++) {
            if (messages.get(index) instanceof AssistantMessage assistant) {
                for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                    calls.add(call.id());
                }
            }
        }
        for (int index = from; index < messages.size(); index++) {
            if (messages.get(index) instanceof ToolResponseMessage toolResponse) {
                for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                    if (!calls.contains(response.id())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    // ── 清除单调（L1 占位符单向优先） ──────────────────────────────────────────

    /**
     * incoming 里已清除的工具结果：{@code toolCallId → 占位符正文}。
     */
    private static Map<String, String> clearedToolResults(List<Message> messages) {
        Map<String, String> cleared = new LinkedHashMap<>();
        for (Message message : messages) {
            if (message instanceof ToolResponseMessage toolResponse) {
                for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                    if (isClearedPlaceholder(response.responseData())) {
                        cleared.put(response.id(), response.responseData());
                    }
                }
            }
        }
        return cleared;
    }

    /**
     * 把消息里对应的工具结果换成占位符（已是占位符/无对应项时原样返回）。
     */
    private static Message clearedCopy(Message message, Map<String, String> clearedById) {
        if (clearedById.isEmpty() || !(message instanceof ToolResponseMessage toolResponse)) {
            return message;
        }
        List<ToolResponseMessage.ToolResponse> responses = null;
        List<ToolResponseMessage.ToolResponse> current = toolResponse.getResponses();
        for (int index = 0; index < current.size(); index++) {
            ToolResponseMessage.ToolResponse response = current.get(index);
            String placeholder = clearedById.get(response.id());
            if (placeholder == null || isClearedPlaceholder(response.responseData())) {
                continue;
            }
            if (responses == null) {
                responses = new ArrayList<>(current);
            }
            responses.set(index, new ToolResponseMessage.ToolResponse(response.id(), response.name(), placeholder));
        }
        if (responses == null) {
            return message;
        }
        return ToolResponseMessage.builder().responses(responses).metadata(toolResponse.getMetadata()).build();
    }

    // ── 分块 ────────────────────────────────────────────────────────────────

    /**
     * 压缩摘要前缀（不属于任何 run）的块键。
     */
    private static final String UNOWNED = "";

    private static List<Block> blocksOf(List<Message> current) {
        Map<String, Block> blocks = new LinkedHashMap<>();
        if (current == null) {
            return List.of();
        }
        for (Message message : current) {
            if (message == null || isCompactionDigest(message)) {
                continue;
            }
            String runId = runIdOf(message);
            if (runId == null) {
                // 无归属消息不属于任何一轮：不收养、不合并（摘要前缀由 merge 单独处理）。
                continue;
            }
            String key = runId;
            Block block = blocks.get(key);
            if (block == null) {
                blocks.put(key, new Block(runId, Math.max(0L, turnStartedAtOf(message)), new ArrayList<>(List.of(message))));
            } else {
                block.messages.add(message);
            }
        }
        return blocks.isEmpty() ? List.of() : new ArrayList<>(blocks.values());
    }

    private static final class Block {

        private final String runId;

        private final long turnStartedAtMs;

        private final List<Message> messages;

        Block(String runId, long turnStartedAtMs, List<Message> messages) {
            this.runId = runId;
            this.turnStartedAtMs = turnStartedAtMs;
            this.messages = messages;
        }

    }

    /**
     * 按消息类型重建（metadata 是唯一要改的东西；正文/工具调用/工具结果原样保留）。
     */
    private static Message rebuild(Message message, Map<String, Object> metadata) {
        if (message instanceof AssistantMessage assistant) {
            return AssistantMessage.builder()
                    .content(assistant.getText())
                    .properties(metadata)
                    .toolCalls(assistant.getToolCalls())
                    .build();
        }
        if (message instanceof ToolResponseMessage toolResponse) {
            return ToolResponseMessage.builder().responses(toolResponse.getResponses()).metadata(metadata).build();
        }
        if (message instanceof UserMessage) {
            return UserMessage.builder().text(message.getText()).metadata(metadata).build();
        }
        if (message instanceof SystemMessage) {
            return SystemMessage.builder().text(message.getText()).metadata(metadata).build();
        }
        throw new IllegalStateException("Unsupported memory message type: " + message.getMessageType());
    }

}
