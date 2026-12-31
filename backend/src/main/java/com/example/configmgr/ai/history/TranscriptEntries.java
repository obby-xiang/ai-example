package com.example.configmgr.ai.history;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.context.ToolResultClearing;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultUserText;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.jackson.JsonValues;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 把"一轮历史"投影成 transcript 条目（B2 的唯一投影口）。
 *
 * <p><b>工具原文的来源</b>：终态条目优先取 {@link PendingToolCall#getResultText()}（用户面原文），
 * 只有拿不到时才回落到历史里的 {@code responseData}，且<b>绝不</b>把 L1 占位符写进 transcript。
 * 这样即使 {@code chat:mem} 已被压缩/窗口改写成占位符，用户展示原文也不会被污染。
 *
 * <p><b>压缩摘要按内部来源保留</b>：只有 metadata 明确标记 {@code origin=COMPACTION_SUMMARY}
 * 才投影为 assistant，其他合成提示仍由 {@link SyntheticMessages#isSynthetic(Message)} 过滤。
 * 来源只存于转录条目，公开历史载荷不透出该来源或摘要的内部 reasoning。
 */
@Slf4j
public final class TranscriptEntries {

    private static final String REASONING_KEY = "reasoningContent";

    private static final String STOPPED_KEY = "stopped";

    private static final String TRUNCATED_KEY = "truncated";

    private static final String TOOL_CALL_STATES_KEY = "toolCallStates";

    /**
     * 完整 JSON 文档读取器：由唯一 mapper 派生并拒绝尾随 token。
     *
     * <p>{@code readTree} 只读首个根节点，{@code {"a":1}{"b":2}} 或"对象 + 说明文本"都会被当作对象；
     * 提交值判定要求整段原文就是一份 JSON 文档，故在这里启用
     * {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS}（不改 {@link AiJsonUtils} 冻结基线，
     * 与 {@code AiConfigService.REQUEST_EXTRA_BODY_READER} 同一派生手法）。
     */
    private static final ObjectReader JSON_DOCUMENT_READER = AiJsonUtils.OBJECT_MAPPER
            .readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public static final String ERROR_CODE_KEY = "errorCode";

    public static final String ERROR_MESSAGE_KEY = "errorMessage";

    /**
     * 预检报告里属于<b>展示面</b>的键：target（卡头业务标题）、impact（影响面）、
     * configSummary（创建配置摘要）、conditionSummary（条件摘要）、publishMode（权威发布模式）。
     *
     * <p>{@code checks}（含文件指纹等内部结论）与 {@code reportHash} 是内部预检明细，
     * <b>不落展示历史</b> —— 实时帧里的完整报告口径不变。
     */
    private static final List<String> PREFLIGHT_DISPLAY_KEYS = List.of("target", "impact", "configSummary",
            "conditionSummary", "publishMode");

    private TranscriptEntries() {
    }

    public static TranscriptEntry user(String runId, long turnStartedAtMs, long atMs, String text) {
        return new TranscriptEntry(entryId(runId, "user", null), "user", runId, turnStartedAtMs, atMs, text,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
    }

    /**
     * 挂起批次的早期条目（status=pending）；终态写点会用同一 entryId 覆盖。
     */
    public static TranscriptEntry assistant(String runId, long turnStartedAtMs, long atMs, String text,
                                            List<TranscriptEntry.ToolCallView> toolCalls, Map<String, Object> toolCallStates) {
        return new TranscriptEntry(assistantEntryId(runId, toolCalls), "assistant", runId, turnStartedAtMs,
                atMs, text, null, null, null, toolCalls, toolCallStates, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * 单条工具结果（早期 pending / 终态同键覆盖）。
     */
    public static TranscriptEntry tool(String runId, long turnStartedAtMs, long atMs, String toolCallId, String name,
                                       String kind2, String status, String result) {
        return new TranscriptEntry(toolEntryId(runId, toolCallId), "tool", runId, turnStartedAtMs, atMs, null,
                null, null, null, null, null, toolCallId, name, kind2, status, result, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    /**
     * 一轮终态历史 → 本轮条目（只投影<b>本 run</b>的 assistant/tool，避免把快照里携带的旧轮重复写入）。
     *
     * <p>判据：工具条目的 toolCallId 必须出现在本 run 的 pending 表；assistant 可以含本 run 的
     * 工具调用、实际正文/思考，或它是历史里最后一条 assistant（成功/取消/失败写点追加的终稿/半截/错误事实）。
     * 无工具调用的多段正文按历史下标各持独立 entryId，避免互相覆盖。用户条目由轮首或终态补写点负责。
     *
     * @param includeLastAssistant 是否允许追加最后一条 assistant；失败只有形成本轮失败消息时才传 true
     */
    /**
     * 同上，并让 tool 条目使用<b>与 assistant {@code toolCallStates} 同一份</b>已解析状态。
     *
     * <p>为什么必须传：tool 条目与 assistant 状态各算一遍（一个查台账、一个不查）就会分叉成
     * {@code assistant=EXECUTED} 而 {@code tool=APPROVED}。调用方在同一次遍历里解析一次，两边共用。
     *
     * @param resolvedStatusByToolCallId toolCallId → 已解析 status（生产路径必填，与 assistant 状态同源）
     * @param executedInLedger           同一会计口径的台账谓词：<b>仅</b>用于 statuses 缺失时的 fallback，
     *                                   保证回落也带台账证据（不会把已执行卡回落成 APPROVED）
     */
    public static List<TranscriptEntry> fromRunTerminal(List<Message> messages, Map<String, PendingToolCall> pendings,
                                                        String runId, long turnStartedAtMs, boolean includeLastAssistant,
                                                        Map<String, String> resolvedStatusByToolCallId, Predicate<String> executedInLedger) {
        if (CollectionUtils.isEmpty(messages) || StringUtils.isBlank(runId)) {
            return List.of();
        }
        Map<String, String> statuses = MapUtils.emptyIfNull(resolvedStatusByToolCallId);
        int lastAssistant = lastAssistantIndex(messages);
        int currentRunStart = currentRunStart(messages);
        List<TranscriptEntry> out = new ArrayList<>();
        long atMs = System.currentTimeMillis();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message == null) {
                continue;
            }
            if (SyntheticMessages.isCompactionSummary(message)) {
                out.add(compactionSummaryEntry(message, i, runId, turnStartedAtMs, atMs));
                continue;
            }
            if (SyntheticMessages.isSynthetic(message)) {
                continue;
            }
            if (message instanceof AssistantMessage assistant) {
                TranscriptEntry entry = assistantEntry(assistant, i, currentRunStart, lastAssistant,
                        includeLastAssistant, pendings, runId, turnStartedAtMs, atMs);
                if (entry != null) {
                    out.add(entry);
                }
            } else if (message instanceof ToolResponseMessage toolResponse) {
                out.addAll(toolEntries(toolResponse, pendings, statuses, executedInLedger, runId, turnStartedAtMs, atMs));
            }
        }
        return out.isEmpty() ? List.of() : out;
    }

    private static int lastAssistantIndex(List<Message> messages) {
        int lastAssistant = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof AssistantMessage) {
                lastAssistant = i;
            }
        }
        return lastAssistant;
    }

    private static int currentRunStart(List<Message> messages) {
        int currentRunStart = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof UserMessage user && !SyntheticMessages.isSynthetic(user)) {
                currentRunStart = i;
            }
        }
        return currentRunStart;
    }

    public static final String TRANSCRIPT_TEXT_ID_KEY = "transcriptTextId";

    public static String textEntryId(String runId, AssistantMessage assistant, int index) {
        Object stableId = assistant.getMetadata() == null ? null : assistant.getMetadata().get(TRANSCRIPT_TEXT_ID_KEY);
        String suffix = stableId == null || StringUtils.isBlank(String.valueOf(stableId))
                ? String.valueOf(index) : String.valueOf(stableId);
        return entryId(runId, "assistant", "text-" + suffix);
    }

    private static TranscriptEntry compactionSummaryEntry(Message message, int index, String runId,
                                                          long turnStartedAtMs, long atMs) {
        return new TranscriptEntry(entryId(runId, "assistant", "text-" + index), "assistant", runId,
                turnStartedAtMs, atMs, message.getText(), null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null)
                .withOrigin(SyntheticMessages.ORIGIN_COMPACTION_SUMMARY);
    }

    public static String visibleReasoning(AssistantMessage assistant, List<TranscriptEntry.ToolCallView> calls,
                                          Map<String, Object> states) {
        String reasoning = stringOf(assistant.getMetadata(), REASONING_KEY);
        List<TranscriptEntry.ToolCallView> effectiveCalls = ListUtils.emptyIfNull(calls);
        if (reasoning == null || effectiveCalls.isEmpty()) {
            return reasoning;
        }
        Map<String, Object> effectiveStates = MapUtils.emptyIfNull(states);
        for (TranscriptEntry.ToolCallView call : effectiveCalls) {
            Object state = call == null ? null : effectiveStates.get(call.id());
            if (!(state instanceof Map<?, ?> values)
                    || !(values.get("transcriptReasoningVisible") instanceof Boolean visible
                    && BooleanUtils.isFalse(visible))) {
                return reasoning;
            }
        }
        return null;
    }

    private static boolean isTrueFlag(Object value) {
        return value instanceof Boolean bool && BooleanUtils.isTrue(bool);
    }

    private static TranscriptEntry assistantEntry(AssistantMessage assistant, int index, int currentRunStart,
                                                  int lastAssistant, boolean includeLastAssistant, Map<String, PendingToolCall> pendings, String runId,
                                                  long turnStartedAtMs, long atMs) {
        List<TranscriptEntry.ToolCallView> allCalls = toolCalls(assistant);
        List<TranscriptEntry.ToolCallView> calls = allCalls.stream()
                .filter(call -> isTranscriptVisible(call.id(), pendings)).toList();
        boolean hasOwnToolCall = !calls.isEmpty() && calls.stream()
                .anyMatch(call -> call.id() != null && pendings.containsKey(call.id()));
        if (index < currentRunStart || assistant.hasToolCalls() && !hasOwnToolCall) {
            return null;
        }
        Map<String, Object> metadata = assistant.getMetadata();
        boolean hasVisibleContent = StringUtils.isNotBlank(assistant.getText())
                || StringUtils.isNotBlank(stringOf(metadata, REASONING_KEY));
        boolean hasFailureFacts = StringUtils.isNotBlank(stringOf(metadata, ERROR_CODE_KEY))
                || StringUtils.isNotBlank(stringOf(metadata, ERROR_MESSAGE_KEY));
        if (!hasOwnToolCall && !hasVisibleContent
                && !(includeLastAssistant && index == lastAssistant && hasFailureFacts)) {
            return null;
        }
        Map<String, Object> states = visibleStates(metadata, pendings);
        String entryId;
        if (calls.isEmpty()) {
            entryId = textEntryId(runId, assistant, index);
        } else {
            List<TranscriptEntry.ToolCallView> identityCalls = allCalls.stream()
                    .filter(call -> isTranscriptIdentityCandidate(call.id(), pendings)).toList();
            entryId = assistantEntryId(runId, identityCalls);
        }
        return new TranscriptEntry(entryId, "assistant", runId, turnStartedAtMs, atMs, assistant.getText(),
                visibleReasoning(assistant, calls, states),
                metadata != null && isTrueFlag(metadata.get(STOPPED_KEY)) ? Boolean.TRUE : null,
                metadata != null && isTrueFlag(metadata.get(TRUNCATED_KEY)) ? Boolean.TRUE : null,
                calls.isEmpty() ? null : calls, states, null, null, null, null, null, null, null, null, null, null,
                stringOf(metadata, ERROR_CODE_KEY), stringOf(metadata, ERROR_MESSAGE_KEY), null, null, null, null);
    }

    private static boolean isTranscriptVisible(String toolCallId, Map<String, PendingToolCall> pendings) {
        PendingToolCall pending = toolCallId == null ? null : pendings.get(toolCallId);
        return pending == null || pending.isTranscriptSegmentRequired();
    }

    /**
     * assistant entryId 的身份候选：普通可见调用 + 已结算的跨任务 mismatch（展示仍只按可见项过滤）。
     */
    private static boolean isTranscriptIdentityCandidate(String toolCallId, Map<String, PendingToolCall> pendings) {
        if (isTranscriptVisible(toolCallId, pendings)) {
            return true;
        }
        PendingToolCall pending = toolCallId == null ? null : pendings.get(toolCallId);
        return isSettledContextMismatch(pending);
    }

    private static Map<String, Object> visibleStates(Map<String, Object> metadata,
                                                     Map<String, PendingToolCall> pendings) {
        Map<String, Object> states = new LinkedHashMap<>(mapOf(metadata, TOOL_CALL_STATES_KEY));
        states.keySet().removeIf(toolCallId -> !isTranscriptVisible(toolCallId, pendings));
        return states;
    }

    private static List<TranscriptEntry> toolEntries(ToolResponseMessage toolResponse,
                                                     Map<String, PendingToolCall> pendings, Map<String, String> statuses, Predicate<String> executedInLedger,
                                                     String runId, long turnStartedAtMs, long atMs) {
        List<TranscriptEntry> out = new ArrayList<>();
        for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
            PendingToolCall pending = response.id() == null ? null : pendings.get(response.id());
            if (pending == null) {
                // 不属于本 run 的旧工具结果：保留在 memory/既有 transcript 里，不重复写
                continue;
            }
            if (!pending.isTranscriptSegmentRequired()) {
                continue;
            }
            String result = resultOf(pending, response.responseData());
            if (result == null) {
                continue;
            }
            EnvelopeFacts facts = factsOf(pending, response.responseData());
            String status = statuses.get(response.id());
            if (status == null) {
                // 缺失 status 的回落也必须带同一份台账证据（否则可能 assistant=EXECUTED、tool=APPROVED）
                status = settledStatus(pending, executedInLedger);
            }
            out.add(new TranscriptEntry(toolEntryId(runId, response.id()), "tool", runId, turnStartedAtMs, atMs,
                    null, null, null, null, null, null, response.id(),
                    StringUtils.isNotBlank(pending.getName()) ? pending.getName() : response.name(), pending.getKind(), status, result,
                    facts.code(), facts.truncated(), facts.strategy(), facts.originalChars(), facts.returnedChars(),
                    null, null, pending.effectiveOutcome().wire(), null, null, null));
        }
        return out.isEmpty() ? List.of() : out;
    }

    /**
     * 每张卡<b>只解析一次</b>状态：{@code toolCallId → 已解析 status}（未决且 {@code executed} 或台账命中
     * ⇒ {@code EXECUTED}）。{@code executedInLedger} 只在未决状态下被问一次，同一张卡不会重复全表读。
     *
     * <p>批次结算写点用它：assistant 的 {@code toolCallStates} 与 tool 条目的 status 必须同源，
     * 否则会出现 assistant=EXECUTED 而 tool=APPROVED 的分叉。
     */
    public static Map<String, String> settledStatuses(List<PendingToolCall> pendings,
                                                      Predicate<String> executedInLedger) {
        Map<String, String> statuses = new LinkedHashMap<>();
        if (pendings == null) {
            return Map.of();
        }
        for (PendingToolCall pending : pendings) {
            if (pending == null || pending.getToolCallId() == null) {
                continue;
            }
            statuses.put(pending.getToolCallId(), settledStatus(pending, executedInLedger));
        }
        return statuses.isEmpty() ? Map.of() : statuses;
    }

    /**
     * 用已解析 status 生成段级状态映射（{@link #settledStatuses} 的产物；缺失 id 不写）。
     */
    public static Map<String, Object> statesFrom(List<PendingToolCall> pendings, Map<String, String> statuses) {
        Map<String, Object> states = new LinkedHashMap<>();
        if (pendings == null) {
            return Map.of();
        }
        Map<String, String> resolved = MapUtils.emptyIfNull(statuses);
        for (PendingToolCall pending : pendings) {
            if (pending == null || pending.getToolCallId() == null) {
                continue;
            }
            String status = resolved.get(pending.getToolCallId());
            if (status == null) {
                continue;
            }
            states.put(pending.getToolCallId(), toolCallState(pending, status));
        }
        return states.isEmpty() ? Map.of() : states;
    }

    /**
     * 单条待决条目 → 历史段状态（{@code {status, outcome?, code?, kind?, decision?, decidedAt?,
     * submittedValues?, preflight?}}）。
     *
     * <p><b>唯一投影</b>：{@code /history}（transcript）与记忆窗口的 {@code toolCallStates}
     * 都从这里派生，避免"刷新看到的卡"与"模型回放看到的卡"各说一套。
     * {@code status} 由调用方给出（可能是升格后的 {@link PendingToolCall#EXECUTED}）：
     * 未决状态不写 {@code outcome}（写 unknown 会让前端把"等待中"兜底成失败）。
     *
     * <p>{@code preflight} 只带展示摘要（{@link #displayPreflight}）：终态刷新后卡头仍能按业务
     * 标题渲染，而不是退回工具名；内部明细不随历史新暴露。
     *
     * <p>{@code submittedValues} 只在<b>成功终态</b>的前端工具结果上写：结果原文必须是<b>整段</b>完整
     * JSON 文档且根节点是对象，值就是那段原文。普通文本、坏 JSON、尾随内容、
     * 数组、字符串、数字、布尔与 {@code null} 都不代表提交值，一律省略该键。
     *
     * <p>两端职责：后端唯一 JSON 能力是 {@link AiJsonUtils#OBJECT_MAPPER}（这里派生带
     * {@code FAIL_ON_TRAILING_TOKENS} 的 {@code ObjectReader} 做完整文档校验，判定"是不是提交值对象"）；
     * 前端 {@code parts.ts#submittedValuesFromResult} 负责提交值反序列化与展示形状校验。两端的
     * "完整 JSON 文档 + 对象根"口径必须一致。
     */
    public static Map<String, Object> toolCallState(PendingToolCall pending, String status) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", status);
        state.put("transcriptSegmentRequired", pending.isTranscriptSegmentRequired());
        state.put("transcriptReasoningVisible", pending.isTranscriptReasoningVisible());
        boolean terminal = ObjectUtils.notEqual(PendingToolCall.PENDING, status)
                && ObjectUtils.notEqual(PendingToolCall.APPROVED, status);
        ToolResultEnvelope projected = ToolResultEnvelope.fromPending(pending, pending.getArguments(),
                pending.getResultText());
        ToolOutcome outcome = terminal ? ToolOutcome.fromWire(projected.outcome()) : pending.effectiveOutcome();
        if (outcome == null) {
            outcome = ToolOutcome.UNKNOWN;
        }
        if (terminal) {
            state.put("outcome", outcome.wire());
        }
        String code = terminal ? projected.code() : pending.effectiveCode();
        if (code != null) {
            state.put("code", code);
        }
        String kind = pending.getKind();
        if (StringUtils.isNotBlank(kind)) {
            state.put("kind", kind);
        }
        String decision = decisionOf(pending, status);
        if (decision != null) {
            state.put("decision", decision);
        }
        if (pending.getResolvedAtMs() > 0) {
            state.put("decidedAt", pending.getResolvedAtMs());
        }
        if (PendingToolCall.KIND_FRONTEND.equals(kind)
                && AiToolNames.GENERATIVE_FORM.equals(pending.getName())
                && isRetainedFrontendSubmission(pending, status)
                && isJsonObjectDocument(pending.getResultText())) {
            state.put("submittedValues", pending.getResultText());
        }
        putConfirmedExportValues(state, pending, kind, status);
        putConfirmedImportValues(state, pending, kind, status);
        Map<String, Object> target = projected.target();
        if (MapUtils.isNotEmpty(target)) {
            state.put("target", target);
        }
        putUserTextAndPreflight(state, pending, outcome, code, target);
        return state;
    }

    private static void putUserTextAndPreflight(Map<String, Object> state, PendingToolCall pending,
                                                ToolOutcome outcome, String code, Map<String, Object> target) {
        Map<String, Object> userTextArgs = new LinkedHashMap<>();
        if (ErrorCodes.PRECHECK_FAILED.equals(code)) {
            userTextArgs.putAll(ToolResultUserText.preflightUserTextArgs(pending.getPreflight()));
        }
        Map<String, Object> displayArgs = new LinkedHashMap<>(target);
        displayArgs.putAll(userTextArgs);
        String userTextCode = ToolResultUserText.userTextCode(outcome, pending.getName(), code, displayArgs);
        if (userTextCode != null) {
            state.put("userTextCode", userTextCode);
        }
        if (MapUtils.isNotEmpty(userTextArgs)) {
            state.put("userTextArgs", userTextArgs);
        }
        Map<String, Object> preflight = displayPreflight(pending.getName(), pending.getPreflight());
        if (MapUtils.isNotEmpty(preflight)) {
            state.put("preflight", preflight);
        }
    }

    /**
     * {@code resultText} 是否为<b>整段</b>完整 JSON 文档且根节点是对象。
     *
     * <p>只有对象能承载"提交值"；数组、标量与 {@code null} 不是表单值，坏 JSON 与普通文本同理。
     * 校验必须覆盖整段原文：{@code readTree} 只认首个根节点，对象后附另一个 JSON 或说明文本
     * 都会被它漏过。故用 {@link AiJsonUtils#OBJECT_MAPPER} 派生、启用
     * {@link DeserializationFeature#FAIL_ON_TRAILING_TOKENS} 的 {@link ObjectReader} 做完整文档校验。
     * 进入解析前先去除前导 Java 空白并预检首个字符是否为左花括号（{@code &#123;}）：非该候选直接按
     * 普通文本返回 false，不进入解析、不记录日志；只有左花括号候选解析失败时才按非 JSON 对象处理，
     * 记录 WARN 与异常（仅长度，不记原文）。
     *
     * @param text 工具结果原文，可为空
     * @return 整段原文是 JSON 对象文档时为 {@code true}
     */
    private static boolean isJsonObjectDocument(String text) {
        if (StringUtils.isBlank(text)) {
            return false;
        }
        if (!Strings.CS.startsWith(StringUtils.stripStart(text, null), "{")) {
            return false;
        }
        try {
            JsonNode node = JSON_DOCUMENT_READER.readValue(text);
            return node != null && node.isObject();
        } catch (JsonProcessingException ex) {
            log.warn("transcript tool result is not a complete JSON document; treating as plain text textLength={}",
                    StringUtils.length(text), ex);
            return false;
        }
    }

    /**
     * 宿主已受理的 start_export 筛选值：仅 {@code {taskId, items, revision, fingerprint}}，
     * 供历史只读卡在刷新后回填；批准依据只认条目 kind/status（取消、拒绝、mismatch 优先排除；
     * 预批准 BLOCKED 的初始 arguments 不是受理证据），参数缺项或契约不完整时不写，
     * 绝不改写原始 args/resultText。批准后 failed/blocked/unknown 同样保留提交值。
     */
    private static void putConfirmedExportValues(Map<String, Object> state, PendingToolCall pending,
                                                 String kind, String status) {
        if (!PendingToolCall.KIND_CONFIRM.equals(kind) || !AiToolNames.START_EXPORT.equals(pending.getName())
                || !isAcceptedConfirm(pending, status)) {
            return;
        }
        String projected = confirmedExportValues(pending.getArguments());
        if (projected != null) {
            state.put("submittedValues", projected);
        }
    }

    /**
     * 宿主已受理的 {@code start_precheck} 导入提交值：仅 {@code KIND_CONFIRM + start_precheck} 且
     * 批准/执行受理（取消、拒绝、mismatch 与预批准状态优先排除）时，把
     * {@code pending.preflight.submission} 按白名单投影为 {@code submittedValues} 字符串；
     * 批准后 failed/blocked/unknown 保留提交值，未受理与无快照不投影。
     */
    private static void putConfirmedImportValues(Map<String, Object> state, PendingToolCall pending,
                                                 String kind, String status) {
        if (!PendingToolCall.KIND_CONFIRM.equals(kind) || !AiToolNames.START_PRECHECK.equals(pending.getName())
                || !isAcceptedConfirm(pending, status)) {
            return;
        }
        String projected = confirmedImportSubmission(pending.getPreflight());
        if (projected != null) {
            state.put("submittedValues", projected);
        }
    }

    /**
     * CONFIRM 条目是否已有批准/执行受理事实：原始 status 为 APPROVED/EXECUTED 证明受理，
     * 但取消、拒绝、mismatch 优先排除；预批准 PENDING/BLOCKED 不构成受理证据。
     */
    private static boolean isAcceptedConfirm(PendingToolCall pending, String status) {
        if (!PendingToolCall.KIND_CONFIRM.equals(pending.getKind()) || pending.isCommitting()
                || isCancelRejectOrMismatch(pending, status)) {
            return false;
        }
        return PendingToolCall.APPROVED.equals(pending.getStatus())
                || PendingToolCall.EXECUTED.equals(pending.getStatus());
    }

    /**
     * 前端工具提交值保留口径：GF 的权威 resultText 在已受理后保留（含 failed/blocked/unknown），
     * 取消、拒绝、mismatch 不写值。
     */
    private static boolean isRetainedFrontendSubmission(PendingToolCall pending, String status) {
        return !isCancelRejectOrMismatch(pending, status);
    }

    private static boolean isCancelRejectOrMismatch(PendingToolCall pending, String status) {
        ToolOutcome outcome = pending.effectiveOutcome();
        return ErrorCodes.TASK_CONTEXT_MISMATCH.equals(pending.effectiveCode())
                || outcome == ToolOutcome.CANCELLED || outcome == ToolOutcome.REJECTED
                || PendingToolCall.CANCELLED.equals(status) || PendingToolCall.FRONTEND_CANCELLED.equals(status)
                || PendingToolCall.REJECTED.equals(status) || PendingToolCall.REJECTED_ARGUMENTS.equals(status);
    }

    private static String confirmedImportSubmission(Map<String, Object> preflight) {
        if (MapUtils.isEmpty(preflight)) {
            return null;
        }
        Map<String, Object> submission = asMap(preflight.get("submission"));
        if (submission == MISSING_MAP) {
            return null;
        }
        String mode = textOf(submission.get("mode"));
        List<String> defCodes = codeListOf(submission.get("defCodes"));
        List<Map<String, Object>> files = whitelistedSubmissionFiles(submission.get("files"));
        List<Map<String, Object>> serverFiles = whitelistedServerFiles(submission.get("serverFiles"));
        if (mode == null || CollectionUtils.isEmpty(defCodes) || CollectionUtils.isEmpty(files)
                || CollectionUtils.isEmpty(serverFiles)) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("defCodes", defCodes);
        out.put("files", files);
        out.put("serverFiles", serverFiles);
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(out);
        } catch (JsonProcessingException ex) {
            log.warn("confirmed import submission could not be serialized; skipping projection", ex);
            return null;
        }
    }

    private static List<Map<String, Object>> whitelistedSubmissionFiles(Object raw) {
        if (!(raw instanceof List<?> items) || CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : items) {
            Map<String, Object> file = asMap(item);
            if (file == MISSING_MAP) {
                return List.of();
            }
            String uploadFileId = textOf(file.get("uploadFileId"));
            String fileName = textOf(file.get("fileName"));
            String type = textOf(file.get("type"));
            List<String> covered = codeListOf(file.get("coveredDefCodes"));
            Object size = file.get("size");
            boolean hasSize = size != null;
            if (uploadFileId == null || fileName == null || type == null || CollectionUtils.isEmpty(covered)
                    || (hasSize && !(size instanceof Number))) {
                return List.of();
            }
            Map<String, Object> projected = new LinkedHashMap<>();
            projected.put("uploadFileId", uploadFileId);
            projected.put("fileName", fileName);
            if (hasSize) {
                projected.put("size", size);
            }
            projected.put("type", type);
            projected.put("coveredDefCodes", covered);
            out.add(projected);
        }
        return out;
    }

    private static List<Map<String, Object>> whitelistedServerFiles(Object raw) {
        if (!(raw instanceof List<?> items) || CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : items) {
            Map<String, Object> serverFile = asMap(item);
            if (serverFile == MISSING_MAP) {
                return List.of();
            }
            String defCode = textOf(serverFile.get("defCode"));
            String fileName = textOf(serverFile.get("fileName"));
            String fileType = textOf(serverFile.get("fileType"));
            String storageKey = textOf(serverFile.get("storageKey"));
            if (defCode == null || fileName == null || fileType == null || storageKey == null) {
                return List.of();
            }
            Map<String, Object> projected = new LinkedHashMap<>();
            projected.put("defCode", defCode);
            projected.put("fileName", fileName);
            projected.put("fileType", fileType);
            projected.put("storageKey", storageKey);
            out.add(projected);
        }
        return out;
    }

    private static String textOf(Object value) {
        return value instanceof String text ? StringUtils.trimToNull(text) : null;
    }

    private static List<String> codeListOf(Object raw) {
        if (!(raw instanceof List<?> items) || CollectionUtils.isEmpty(items)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : items) {
            String code = textOf(item);
            if (code == null) {
                return List.of();
            }
            out.add(code);
        }
        return out;
    }

    private static String confirmedExportValues(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            JsonNode validated = JSON_DOCUMENT_READER.readValue(argumentsJson);
            if (validated == null || !validated.isObject()) {
                return null;
            }
            JsonNode arguments = JSON_DOCUMENT_READER.readValue(PendingToolCall.displayArguments(argumentsJson));
            if (arguments == null || !arguments.isObject()) {
                return null;
            }
            JsonNode items = arguments.get("items");
            JsonNode fingerprint = arguments.get("fingerprint");
            if (JsonValues.longValueExact(arguments.get("taskId")) == null
                    || JsonValues.longValueExact(arguments.get("revision")) == null
                    || items == null || !items.isArray() || items.isEmpty()
                    || fingerprint == null || !fingerprint.isTextual()
                    || StringUtils.isBlank(fingerprint.asText())) {
                return null;
            }
            ObjectNode projected = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
            projected.set("taskId", arguments.get("taskId"));
            projected.set("items", items);
            projected.set("revision", arguments.get("revision"));
            projected.set("fingerprint", fingerprint);
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(projected);
        } catch (JsonProcessingException ex) {
            log.warn("confirmed start_export values arguments are not parseable JSON; skipping projection argumentsLength={}",
                    StringUtils.length(argumentsJson), ex);
            return null;
        }
    }

    /**
     * 预检报告 → 展示摘要（白名单 {@link #PREFLIGHT_DISPLAY_KEYS}）；仅显式 {@code start_review} 工具额外带
     * 白名单复核人提交值 {@code submission={reviewerId}}（只保留合法十进制 reviewerId），供刷新后恢复
     * 已受理但尚无 result 的选择；其他工具不投影 submission。
     *
     * <p>没有 target（渲染不出业务标题）或白名单全空 ⇒ 空 Map：调用方只在非空时写入预检键，
     * 不写空键，旧载荷语义不变（前端"没有就不显示预检区"，卡头回落工具名）。
     *
     * <p>同一份摘要有两个出口：展示历史（{@code toolCallStates.preflight}）与
     * {@code tool_result} 帧（刷新恢复的全量帧重放会跳过已决工具的 {@code suspended}/
     * {@code confirm_request} 帧，结局帧若不带摘要，重建出的卡就丢了业务标题/条件/影响面）。
     * 两处必须同源，避免"刷新看到的卡"与"历史看到的卡"各说一套。
     */
    public static Map<String, Object> displayPreflight(String toolName, Map<String, Object> preflight) {
        if (MapUtils.isEmpty(preflight) || !hasDisplayValue(preflight.get("target"))) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : PREFLIGHT_DISPLAY_KEYS) {
            Object value = preflight.get(key);
            if (hasDisplayValue(value)) {
                out.put(key, value);
            }
        }
        if (AiToolNames.START_REVIEW.equals(toolName)) {
            Map<String, Object> reviewSubmission = reviewSubmissionDisplay(preflight.get("submission"));
            if (MapUtils.isNotEmpty(reviewSubmission)) {
                out.put("submission", reviewSubmission);
            }
        }
        return out;
    }

    /**
     * 复核宿主提交值展示白名单：只保留十进制正整数 {@code reviewerId}，并回写字符串规范值。
     * 其他工具的工具提交值（如导入文件清单）不含 {@code reviewerId}，不会进入展示摘要。
     */
    private static Map<String, Object> reviewSubmissionDisplay(Object rawSubmission) {
        if (!(rawSubmission instanceof Map<?, ?> submission)) {
            return Map.of();
        }
        Object rawReviewerId = submission.get(ReviewAssignmentForm.FIELD_KEY);
        if (!(rawReviewerId instanceof String text)) {
            return Map.of();
        }
        Long reviewerId = ReviewAssignmentForm.parseReviewerId(text);
        if (reviewerId == null) {
            return Map.of();
        }
        return ReviewAssignmentForm.submissionMap(reviewerId);
    }

    private static boolean hasDisplayValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String text) {
            return StringUtils.isNotBlank(text);
        }
        if (value instanceof Map<?, ?> map) {
            return MapUtils.isNotEmpty(map);
        }
        return true;
    }

    private static final Map<String, Object> MISSING_MAP = Map.of("missing", Boolean.TRUE);

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : MISSING_MAP;
    }

    /**
     * 条目实际状态：<b>已执行但条目态仍停在 PENDING/APPROVED</b> 时按 {@link PendingToolCall#EXECUTED}
     * 投影（确认门工具执行后条目态永久停留 APPROVED，只认 status 会把已执行卡刷成"待确认"）。
     *
     * <p>证据只有两个：条目自身的 {@code executed}（执行完成时写入）与台账命中（{@code executedInLedger}）。
     * 两者都没有时原样返回条目态 —— 未执行不能靠猜测升格。
     *
     * <p><b>例外：{@code outcome=blocked} 不升格</b>。认领失败（他实例已认领/已在执行）会把条目写成
     * {@code outcome=blocked} + {@code executed=true}，但本次<b>没有执行</b>；按 executed 升格成
     * {@code EXECUTED} 会让"未执行"显示成已执行。这里投影成 {@link PendingToolCall#BLOCKED}
     * （既有终态，前端映射 blocked）；其余 outcome 不参与本判据（避免扩散）。
     */
    public static String settledStatus(PendingToolCall pending, Predicate<String> executedInLedger) {
        String status = pending.getStatus();
        if (!PendingToolCall.PENDING.equals(status) && !PendingToolCall.APPROVED.equals(status)) {
            return status;
        }
        if (ToolOutcome.fromWire(pending.getOutcome()) == ToolOutcome.BLOCKED) {
            return PendingToolCall.BLOCKED;
        }
        if (pending.isExecuted()) {
            return PendingToolCall.EXECUTED;
        }
        String toolCallId = pending.getToolCallId();
        boolean ledgerHit = executedInLedger != null && toolCallId != null
                && BooleanUtils.isTrue(executedInLedger.test(toolCallId));
        return ledgerHit ? PendingToolCall.EXECUTED : status;
    }

    /**
     * 条目级终态（非 PENDING / APPROVED 的全部状态码）判定：<b>本方法即单一事实源</b>
     * （记忆收敛侧与 transcript 都委托到这里；不写数量，增删状态时不必同步改注释）。
     */
    public static boolean isSettledStatus(String status) {
        return PendingToolCall.EXECUTED.equals(status)
                || PendingToolCall.REJECTED.equals(status)
                || PendingToolCall.REJECTED_ARGUMENTS.equals(status)
                || PendingToolCall.TIMEOUT.equals(status)
                || PendingToolCall.FRONTEND_RESULT.equals(status)
                || PendingToolCall.FRONTEND_CANCELLED.equals(status)
                || PendingToolCall.CANCELLED.equals(status)
                || PendingToolCall.BLOCKED.equals(status)
                || PendingToolCall.SKIPPED.equals(status)
                || PendingToolCall.PRECHECK_FAILED.equals(status);
    }

    /**
     * 已结算的跨任务 mismatch：park 后不可见但仍参与 assistant entryId 身份候选，
     * 批次重写与终态投影共用同一谓词。
     */
    public static boolean isSettledContextMismatch(PendingToolCall pending) {
        return pending != null
                && ErrorCodes.TASK_CONTEXT_MISMATCH.equals(pending.effectiveCode())
                && isSettledStatus(pending.getStatus());
    }

    /**
     * 条目态 → 决策口径，kind-aware：只有 KIND_CONFIRM 的 APPROVED/EXECUTED 可映射 approved；
     * 取消、拒绝（含 mismatch）优先于批准；其它条目返回 null。
     */
    private static String decisionOf(PendingToolCall pending, String status) {
        ToolOutcome outcome = pending.effectiveOutcome();
        if (ErrorCodes.TASK_CONTEXT_MISMATCH.equals(pending.effectiveCode())
                || PendingToolCall.REJECTED.equals(status) || PendingToolCall.REJECTED_ARGUMENTS.equals(status)
                || outcome == ToolOutcome.REJECTED) {
            return "rejected";
        }
        if (PendingToolCall.CANCELLED.equals(status) || PendingToolCall.FRONTEND_CANCELLED.equals(status)
                || outcome == ToolOutcome.CANCELLED) {
            return "cancel";
        }
        if (!PendingToolCall.KIND_CONFIRM.equals(pending.getKind())) {
            return null;
        }
        if (PendingToolCall.APPROVED.equals(pending.getStatus()) || PendingToolCall.EXECUTED.equals(pending.getStatus())
                || PendingToolCall.APPROVED.equals(status) || PendingToolCall.EXECUTED.equals(status)) {
            return "approved";
        }
        return null;
    }

    /**
     * assistant 条目的稳定 id：有工具调用按首个 toolCallId，无调用按轮。
     */
    public static String assistantEntryId(String runId, List<TranscriptEntry.ToolCallView> calls) {
        if (CollectionUtils.isEmpty(calls)) {
            return entryId(runId, "assistant", null);
        }
        String first = calls.getFirst().id();
        return entryId(runId, "assistant", first == null ? "none" : first);
    }

    public static String userEntryId(String runId) {
        return entryId(runId, "user", null);
    }

    public static String toolEntryId(String runId, String toolCallId) {
        return entryId(runId, "tool", toolCallId == null ? "none" : toolCallId);
    }

    private static String entryId(String runId, String kind, String suffix) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("Transcript entries require a runId");
        }
        return suffix == null ? runId + ":" + kind : runId + ":" + kind + ":" + suffix;
    }

    private static List<TranscriptEntry.ToolCallView> toolCalls(AssistantMessage assistant) {
        if (!assistant.hasToolCalls()) {
            return List.of();
        }
        List<TranscriptEntry.ToolCallView> calls = new ArrayList<>(assistant.getToolCalls().size());
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            calls.add(new TranscriptEntry.ToolCallView(call.id(), call.type(), call.name(),
                    PendingToolCall.displayArguments(call.arguments())));
        }
        return calls;
    }

    private static String resultOf(PendingToolCall pending, String fallback) {
        if (pending != null && StringUtils.isNotBlank(pending.getResultText())
                && !ToolResultClearing.isAlreadyCleared(pending.getResultText())) {
            return pending.getResultText();
        }
        if (fallback == null || ToolResultClearing.isAlreadyCleared(fallback)) {
            // 技术占位符不得进入用户展示历史；没有原文就宁可没有这一条（B3 会补节点，不补假原文）
            return null;
        }
        return fallback;
    }

    /**
     * 工具条目的用户面元数据（code / 模型侧截断事实）。
     *
     * <p>终态历史里的 {@code responseData} 是模型侧信封（含 {@code code} 与截断五字段）；
     * transcript 只存用户面原文，因此必须在这里把这两类事实一并落盘 —— 否则刷新后
     * {@code /history} 读 transcript 时信封已不在，截断角标与 {@code userTextCode} 会丢。
     * 旧数据/非信封结果解析失败一律按"无元数据"处理，不影响原文。
     */
    private static EnvelopeFacts factsOf(PendingToolCall pending, String responseData) {
        String code = pending != null && StringUtils.isNotBlank(pending.getCode()) ? pending.getCode() : null;
        if (StringUtils.isBlank(responseData)) {
            return new EnvelopeFacts(code, null, null, null, null);
        }
        try {
            ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(responseData);
            if (envelope == null) {
                return new EnvelopeFacts(code, null, null, null, null);
            }
            String envelopeCode = StringUtils.isNotBlank(envelope.code()) ? envelope.code() : code;
            if (!envelope.truncated()) {
                return new EnvelopeFacts(envelopeCode, null, null, null, null);
            }
            return new EnvelopeFacts(envelopeCode, Boolean.TRUE, envelope.strategy(), envelope.originalChars(),
                    envelope.returnedChars());
        } catch (RuntimeException ex) {
            log.warn("tool result envelope facts unreadable; projecting defaults toolCallId={} responseLength={}",
                    pending == null ? null : pending.getToolCallId(), StringUtils.length(responseData), ex);
            return new EnvelopeFacts(code, null, null, null, null);
        }
    }

    private record EnvelopeFacts(String code, Boolean truncated, String strategy, Integer originalChars,
                                 Integer returnedChars) {
    }

    private static String stringOf(Map<String, Object> metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(key);
        return Objects.toString(value, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Map<String, Object> metadata, String key) {
        if (metadata == null) {
            return Map.of();
        }
        Object value = metadata.get(key);
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

}
