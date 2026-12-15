package com.example.configmgr.ai.context;

import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.projection.ProjectionSummary;
import com.example.configmgr.ai.projection.ToolResultView;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.common.GraphemeText;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * B7-B 纯压缩规划：工具结果步骤 1、已闭合轮次选段、完整性校验、摘要请求构造与覆盖哈希。
 * 不读 Redis、不调用模型、不写任何摘要事实；只产出纯计划供 B7-C 编排执行。
 */
public final class CompactionPlanner {

    public static final int OUTPUT_RESERVE = 8192;
    public static final int SAFE_TOKENS = 8192;
    public static final int BUSINESS_MAX_TOKENS = 8192;
    public static final int C_TOOL_MAX_BYTES = 8192;
    public static final int C_TOOL_MAX_TOKENS = 2048;
    public static final int PLAIN_PREVIEW_MAX_CHARS = 2048;
    public static final long RETENTION_MIN = 4096L;
    public static final long RETENTION_MAX = 32768L;

    public static final String REASON_PLANNED = "PLANNED";
    public static final String REASON_NOT_WORTH = "NOT_WORTH";
    public static final String REASON_RECALIBRATION_REQUIRED = "RECALIBRATION_REQUIRED";
    public static final String REASON_BELOW_THRESHOLD = "BELOW_THRESHOLD";
    public static final String REASON_INTEGRITY_FAILED = "INTEGRITY_FAILED";
    public static final String REASON_NOTHING_TO_COMPRESS = "NOTHING_TO_COMPRESS";
    public static final int SUMMARY_OUTPUT_CONSERVATIVE_TOKENS = 4096;

    public static final String SUMMARY_TAIL_INSTRUCTION = "请将上述非 reasoning 材料合并为新的五段摘要，"
            + "必须按以下五段输出：目标与约束、已完成动作（含 job/artifact id）、未完成与 pending、"
            + "关键事实与数字、下一步建议；不得复述 reasoning，不得粘回整段原文。";

    private static final String REASONING_KIND = "reasoning";
    private static final String TOOL_CALL = "tool_call";
    private static final String TOOL_RESULT = "tool_result";
    private static final String ARTIFACT_REF = "artifact_ref";

    public record Step1Result(ProjectionInput input, boolean changed, List<String> shrunkToolCallIds) {
    }

    public record PlanAttempt(Optional<CompactionPlan> plan, String reason, boolean worthCompacting,
                              boolean needsRecalibration) {
    }

    /**
     * 无模型调用的步骤 1 + 候选选段 dry-run 结果：包含真实 Δ/S_in/S_out/I'_k 与摘要请求，
     * 供调用方用真实成本输入构造 {@link BudgetPolicy.BudgetConfig} 后再做 worth 判定。
     */
    public record DryRun(Step1Result step1, ProjectionInput adjusted, String reason,
                         long fromSeq, long toSeq, long keepTail, long summaryCoveredSeq,
                         int deltaTokens, int summaryInputTokens, int summaryOutputTokens,
                         int compressedTokens, SummaryRequest summaryRequest, boolean overflowEligible) {

        public boolean hasPlan() {
            return REASON_PLANNED.equals(this.reason) && this.summaryRequest != null;
        }

        public BudgetPolicy.Cost completeCost(BudgetPolicy.Cost template) {
            if (template == null) {
                return null;
            }
            return new BudgetPolicy.Cost(this.deltaTokens, this.summaryInputTokens, this.summaryOutputTokens,
                    this.compressedTokens, template.cacheReadMultiplier(), template.cacheWriteMultiplier(),
                    template.summaryOutputPriceRatio(), template.fixedCost());
        }
    }

    /**
     * 03 §4：R = clamp(floor(0.16 × (W − O)), 4096, 32768)。
     */
    public static long retentionTokens(int windowTokens, int outputReserve) {
        long raw = (long) Math.floor(0.16d * ((long) windowTokens - outputReserve));
        return Math.max(RETENTION_MIN, Math.min(RETENTION_MAX, raw));
    }

    public static boolean isOverToolLimit(String text) {
        if (StringUtils.isEmpty(text)) {
            return false;
        }
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        return bytes > C_TOOL_MAX_BYTES || ContextEstimator.estimate(text) > C_TOOL_MAX_TOKENS;
    }

    public static String boundedPreview(String text) {
        if (text == null) {
            return "";
        }
        if (StringUtils.length(text) <= PLAIN_PREVIEW_MAX_CHARS) {
            return text;
        }
        int boundary = GraphemeText.precedingBoundary(text, PLAIN_PREVIEW_MAX_CHARS - 3);
        return text.substring(0, boundary) + "...";
    }

    public static long nonReasoningTokens(TurnFact turn) {
        long total = 0L;
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if (!REASONING_KIND.equals(part.kind()) && payload(part) != null) {
                    total += ContextEstimator.estimate(part.payload());
                }
            }
        }
        return total;
    }

    public static String coveredHash(ProjectionInput input, long coverageTurnSeq) {
        MessageDigest digest = sha256();
        List<TurnFact> turns = sortedTurns(input);
        for (TurnFact turn : turns) {
            if (turn.turnSeq() > coverageTurnSeq) {
                continue;
            }
            digest.update(("T" + turn.turnId() + "\0" + turn.turnSeq() + "\0").getBytes(StandardCharsets.UTF_8));
            for (MessageFact message : sortedMessages(turn)) {
                for (PartFact part : sortedParts(message)) {
                    if (REASONING_KIND.equals(part.kind())) {
                        continue;
                    }
                    String row = message.messageId() + "\0" + part.partId() + "\0" + part.kind() + "\0"
                            + StringUtils.defaultString(part.payload()) + "\0";
                    digest.update(row.getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 校验 ACTIVE 摘要（仅 ACTIVE 合法、覆盖高水位存在、coveredHash 与 canonical 非 reasoning parts 一致）。
     *
     * @throws IllegalStateException 状态非法、覆盖不存在或哈希不一致
     */
    public static ProjectionSummary validateActiveSummary(ProjectionInput input) {
        ProjectionSummary summary = input.summary();
        if (summary == null) {
            return null;
        }
        if (!"ACTIVE".equals(summary.status())) {
            throw new IllegalStateException("projection summary status must be ACTIVE: " + summary.status());
        }
        if (StringUtils.isBlank(summary.content()) || StringUtils.isBlank(summary.coveredHash())) {
            throw new IllegalStateException("projection summary content/coveredHash is required");
        }
        if (summary.summaryCoveredSeq() <= 0L) {
            throw new IllegalStateException("projection summary coveredSeq must be positive");
        }
        List<TurnFact> turns = sortedTurns(input);
        boolean coveredSeqExists = turns.stream().anyMatch(turn -> turn.turnSeq() == summary.summaryCoveredSeq());
        if (!coveredSeqExists) {
            throw new IllegalStateException("projection summary coveredSeq has no matching turn: "
                    + summary.summaryCoveredSeq());
        }
        String expected = coveredHash(input, summary.summaryCoveredSeq());
        if (!expected.equals(summary.coveredHash())) {
            throw new IllegalStateException("projection summary coveredHash mismatch");
        }
        return summary;
    }

    /**
     * 步骤 1：超限普通 tool result 用既有 summaryText 或有界 grapheme preview；已有 ArtifactRef 原样保留引用；
     * 不伪造引用、不新建正文 store、不推进 summaryCoveredSeq。
     */
    public Step1Result shrinkToolResults(ProjectionInput input) {
        List<TurnFact> sorted = sortedTurns(input);
        Set<String> coveredTurnIds = coveredTurnIds(input);
        Set<String> protectedTurnIds = protectedTurnIds(sorted, input);
        List<String> shrunkIds = new ArrayList<>();
        List<ToolResultView> views = new ArrayList<>(input.toolResults());
        for (int i = 0; i < views.size(); i++) {
            ToolResultView view = views.get(i);
            if (view.artifactRef() != null || coveredTurnIds.contains(view.turnId())
                    || protectedTurnIds.contains(view.turnId()) || findTurn(sorted, view.turnId()) == null) {
                continue;
            }
            String raw = firstNonBlank(view.fullText(), viewPayload(input, view));
            if (!isOverToolLimit(raw)) {
                continue;
            }
            String replacement = StringUtils.isNotBlank(view.summaryText())
                    ? view.summaryText() : boundedPreview(raw);
            if (!StringUtils.equals(replacement, raw) || StringUtils.isNotBlank(view.fullText())) {
                views.set(i, new ToolResultView(view.turnId(), view.toolCallId(), null, replacement, null));
                shrunkIds.add(view.toolCallId());
            }
        }
        List<TurnFact> adjustedTurns = new ArrayList<>();
        boolean turnsChanged = false;
        for (TurnFact turn : sorted) {
            TurnFact adjusted = coveredTurnIds.contains(turn.turnId())
                    || protectedTurnIds.contains(turn.turnId()) ? turn : shrinkTurnToolParts(turn, views);
            if (adjusted != turn) {
                turnsChanged = true;
            }
            adjustedTurns.add(adjusted);
        }
        boolean changed = !shrunkIds.isEmpty() || turnsChanged;
        if (!changed) {
            return new Step1Result(input, false, List.of());
        }
        ProjectionInput adjusted = new ProjectionInput(input.systemRules(), input.taskView(),
                input.pendingCards(), adjustedTurns, views, input.pendingTurnIds(), input.tools(),
                input.summary(), adjustedTurns);
        return new Step1Result(adjusted, true, List.copyOf(new LinkedHashSet<>(shrunkIds)));
    }

    private static TurnFact findTurn(List<TurnFact> turns, String turnId) {
        for (TurnFact turn : turns) {
            if (turn.turnId().equals(turnId)) {
                return turn;
            }
        }
        return null;
    }

    private static Set<String> protectedTurnIds(List<TurnFact> sortedTurns, ProjectionInput input) {
        long protectedFrom = protectedTurnBoundary(sortedTurns, input);
        Set<String> ids = new HashSet<>();
        for (TurnFact turn : sortedTurns) {
            if (turn.turnSeq() >= protectedFrom) {
                ids.add(turn.turnId());
            }
        }
        return ids;
    }

    private TurnFact shrinkTurnToolParts(TurnFact turn, List<ToolResultView> views) {
        boolean turnChanged = false;
        List<MessageFact> messages = new ArrayList<>();
        for (MessageFact message : sortedMessages(turn)) {
            MessageFact adjusted = shrinkMessageToolParts(turn.turnId(), message, views);
            if (adjusted != message) {
                turnChanged = true;
            }
            messages.add(adjusted);
        }
        return turnChanged ? new TurnFact(turn.turnId(), turn.turnSeq(), turn.epoch(),
                turn.clientRequestId(), turn.startedAt(), turn.status(), messages) : turn;
    }

    private static MessageFact shrinkMessageToolParts(String turnId, MessageFact message,
                                                       List<ToolResultView> views) {
        List<PartFact> parts = new ArrayList<>();
        boolean messageChanged = false;
        for (PartFact part : sortedParts(message)) {
            PartFact adjusted = shrinkToolPart(turnId, part, views);
            if (adjusted != part) {
                messageChanged = true;
            }
            parts.add(adjusted);
        }
        if (!messageChanged) {
            return message;
        }
        return new MessageFact(message.messageId(), message.messageSeq(), message.role(),
                message.status(), parts, message.metadata());
    }

    private static PartFact shrinkToolPart(String turnId, PartFact part, List<ToolResultView> views) {
        if (!TOOL_RESULT.equals(part.kind())) {
            return part;
        }
        ToolResultView view = findView(views, turnId, part.partId());
        boolean hasRef = view != null && view.artifactRef() != null;
        String raw = view == null ? part.payload()
                : firstNonBlank(view.fullText(), part.payload());
        if (hasRef || !isOverToolLimit(raw)) {
            return part;
        }
        String replacement = view != null && StringUtils.isNotBlank(view.summaryText())
                ? view.summaryText() : boundedPreview(raw);
        return new PartFact(part.partId(), part.partSeq(), part.kind(), replacement);
    }

    public Optional<CompactionPlan> plan(BudgetPolicy.BudgetDecision decision, ProjectionInput input,
                                         int windowTokens, int outputReserve) {
        return attemptPlan(decision, input, windowTokens, outputReserve, false).plan();
    }

    public Optional<CompactionPlan> plan(BudgetPolicy.UsageAnchor anchor, BudgetPolicy.BudgetConfig config,
                                         ProjectionInput input, int windowTokens, int outputReserve,
                                         boolean overflow) {
        return attemptPlan(anchor, config, input, windowTokens, outputReserve, overflow).plan();
    }

    /**
     * 兼容入口也先做无模型调用的步骤 1 与候选 dry-run，再检查已传入 decision；不提前用旧锚点/
     * 未验证 worth 阻断 dry-run。
     */
    public PlanAttempt attemptPlan(BudgetPolicy.BudgetDecision decision, ProjectionInput input,
                                   int windowTokens, int outputReserve, boolean overflow) {
        DryRun dry = dryRun(input, windowTokens, outputReserve, overflow);
        if (decision == null || decision.needsRecalibration()) {
            return new PlanAttempt(Optional.empty(), REASON_RECALIBRATION_REQUIRED, false, true);
        }
        if (!dry.hasPlan()) {
            return new PlanAttempt(Optional.empty(), dry.reason(), false, false);
        }
        if (decision.P() <= decision.T()) {
            return new PlanAttempt(Optional.empty(), REASON_BELOW_THRESHOLD, false, false);
        }
        if (!decision.shouldCompact() || !decision.worthCompacting()) {
            return new PlanAttempt(Optional.empty(), REASON_NOT_WORTH, false, false);
        }
        return new PlanAttempt(Optional.of(buildPlan(decision, dry)), REASON_PLANNED, true, false);
    }

    /**
     * 生产顺序单入口：先 no-model dry-run 得到真实 Δ/S_in/S_out/I'_k，用完整成本配置计算 worth，
     * 再决定是否产出计划；禁止先 shouldCompact=true 再补成本。
     */
    public PlanAttempt attemptPlan(BudgetPolicy.UsageAnchor anchor, BudgetPolicy.BudgetConfig template,
                                   ProjectionInput input, int windowTokens, int outputReserve, boolean overflow) {
        DryRun dry = dryRun(input, windowTokens, outputReserve, overflow);
        if (anchor == null || anchor.promptTokens() == null || anchor.promptTokens() < 0L || template == null) {
            return new PlanAttempt(Optional.empty(), REASON_RECALIBRATION_REQUIRED, false, true);
        }
        if (!dry.hasPlan()) {
            return new PlanAttempt(Optional.empty(), dry.reason(), false, false);
        }
        BudgetPolicy.Cost actualCost = dry.completeCost(template.cost());
        BudgetPolicy.BudgetConfig config = new BudgetPolicy.BudgetConfig(template.windowTokens(),
                template.outputReserve(), template.systemTokens(), template.toolsTokens(), template.businessTokens(),
                template.reasoningTokens(), template.safeTokens(), template.promptDeltaTokens(), template.q(),
                template.h(), template.m(), actualCost);
        BudgetPolicy.BudgetDecision decision = new BudgetPolicy().evaluate(anchor, config);
        if (decision.needsRecalibration()) {
            return new PlanAttempt(Optional.empty(), REASON_RECALIBRATION_REQUIRED, false, true);
        }
        if (decision.P() <= decision.T()) {
            return new PlanAttempt(Optional.empty(), REASON_BELOW_THRESHOLD, false, false);
        }
        if (!decision.shouldCompact() || !decision.worthCompacting()) {
            return new PlanAttempt(Optional.empty(), REASON_NOT_WORTH, false, false);
        }
        return new PlanAttempt(Optional.of(buildPlan(decision, dry)), REASON_PLANNED, true, false);
    }

    /**
     * 无副作用 dry-run：步骤 1 → 完整性/候选选段 → 摘要请求 → 真实成本输入，不读模型、不写摘要。
     */
    public DryRun dryRun(ProjectionInput input, int windowTokens, int outputReserve, boolean overflow) {
        if (input == null) {
            throw new IllegalArgumentException("projection input is required");
        }
        Step1Result step1 = shrinkToolResults(input);
        ProjectionInput adjusted = step1.input();
        validateActiveSummary(adjusted);
        String integrity = findIntegrityViolation(adjusted);
        if (integrity != null || !reasoningSnapshot(input.turns()).equals(reasoningSnapshot(adjusted.turns()))) {
            return emptyDryRun(step1, adjusted, REASON_INTEGRITY_FAILED, overflow);
        }
        List<TurnFact> turns = sortedTurns(adjusted);
        long boundary = pendingTurnBoundary(turns, adjusted);
        List<TurnFact> closed = turns.stream().filter(turn -> turn.turnSeq() < boundary).toList();
        ProjectionSummary summary = adjusted.summary();
        long oldCovered = summary == null ? 0L : summary.summaryCoveredSeq();
        long latestClosed = closed.isEmpty() ? Long.MIN_VALUE : closed.getLast().turnSeq();
        List<TurnFact> candidates = closed.stream()
                .filter(turn -> turn.turnSeq() > oldCovered)
                .filter(turn -> turn.turnSeq() < latestClosed)
                .toList();
        if (candidates.isEmpty()) {
            return emptyDryRun(step1, adjusted, REASON_NOTHING_TO_COMPRESS, overflow);
        }
        long retained = closed.stream().filter(turn -> turn.turnSeq() > oldCovered)
                .mapToLong(CompactionPlanner::nonReasoningTokens).sum();
        int coveredCount = coveredCount(candidates, retained, retentionTokens(windowTokens, outputReserve));
        List<TurnFact> covered = candidates.subList(0, coveredCount);
        if (covered.isEmpty()) {
            return emptyDryRun(step1, adjusted, REASON_NOTHING_TO_COMPRESS, overflow);
        }
        return buildDryRun(step1, adjusted, closed, covered, summary, overflow);
    }

    private DryRun emptyDryRun(Step1Result step1, ProjectionInput adjusted, String reason, boolean overflow) {
        return new DryRun(step1, adjusted, reason, 0L, 0L, 0L, 0L, 0, 0, 0, 0, null, overflow);
    }

    private DryRun buildDryRun(Step1Result step1, ProjectionInput adjusted, List<TurnFact> closed,
                               List<TurnFact> covered, ProjectionSummary summary, boolean overflow) {
        long fromSeq = covered.getFirst().turnSeq();
        long toSeq = covered.getLast().turnSeq();
        long keepTail = closed.stream().filter(turn -> turn.turnSeq() > toSeq)
                .mapToLong(CompactionPlanner::nonReasoningTokens).sum();
        SummaryRequest request = buildSummaryRequest(adjusted, covered,
                summary == null ? null : summary.content());
        int delta = coveredNonReasoningTokens(covered);
        int summaryInput = estimateSummaryRequest(request);
        int currentPrompt = estimateProjectionTokens(adjusted);
        int compressed = Math.max(0, currentPrompt - delta);
        return new DryRun(step1, adjusted, REASON_PLANNED, fromSeq, toSeq, keepTail, toSeq, delta,
                summaryInput, SUMMARY_OUTPUT_CONSERVATIVE_TOKENS, compressed, request, overflow);
    }

    private CompactionPlan buildPlan(BudgetPolicy.BudgetDecision decision, DryRun dry) {
        return new CompactionPlan(decision.P(), decision.T(), decision.B(), dry.fromSeq(),
                dry.toSeq(), dry.keepTail(), dry.summaryCoveredSeq(), decision.q(), decision.h(), decision.m(),
                true, dry.summaryRequest(), REASON_PLANNED, dry.overflowEligible());
    }

    private int coveredCount(List<TurnFact> candidates, long retainedTokens, long retentionTarget) {
        long retained = retainedTokens;
        int count = 0;
        while (count < candidates.size()) {
            long turnTokens = nonReasoningTokens(candidates.get(count));
            if (retained - turnTokens < retentionTarget) {
                break;
            }
            retained -= turnTokens;
            count++;
        }
        return count;
    }

    private static Set<String> coveredTurnIds(ProjectionInput input) {
        Set<String> ids = new HashSet<>();
        if (input.summary() == null) {
            return ids;
        }
        for (TurnFact turn : input.turns()) {
            if (turn.turnSeq() <= input.summary().summaryCoveredSeq()) {
                ids.add(turn.turnId());
            }
        }
        return ids;
    }

    private static int coveredNonReasoningTokens(List<TurnFact> covered) {
        int total = 0;
        for (TurnFact turn : covered) {
            total += (int) Math.min(Integer.MAX_VALUE, nonReasoningTokens(turn));
        }
        return total;
    }

    private static int estimateSummaryRequest(SummaryRequest request) {
        int total = ContextEstimator.estimate(request.systemRules())
                + request.tools().estimatedTokens()
                + ContextEstimator.estimate(request.businessPrefix())
                + ContextEstimator.estimate(request.previousSummary())
                + ContextEstimator.estimate(request.tailInstruction());
        for (String segment : request.deltaSegments()) {
            total += ContextEstimator.estimate(segment);
        }
        return total;
    }

    private static int estimateProjectionTokens(ProjectionInput input) {
        int total = ContextEstimator.estimate(input.systemRules())
                + ContextEstimator.estimate(input.taskView())
                + input.tools().estimatedTokens();
        for (PendingCard card : input.pendingCards()) {
            total += ContextEstimator.estimate("[pending] " + card.id() + "|" + card.type() + "|"
                    + card.status().name());
        }
        if (input.summary() != null) {
            total += ContextEstimator.estimate(input.summary().content());
        }
        for (TurnFact turn : input.turns()) {
            for (MessageFact message : turn.messages()) {
                for (PartFact part : message.parts()) {
                    total += ContextEstimator.estimate(part.payload());
                }
                Object reasoning = message.metadata() == null ? null : message.metadata().get("reasoningContent");
                if (reasoning instanceof String text) {
                    total += ContextEstimator.estimate(text);
                }
            }
        }
        return total;
    }

    public SummaryRequest buildSummaryRequest(ProjectionInput adjusted, List<TurnFact> covered,
                                              String previousSummary) {
        String business = StringUtils.defaultString(adjusted.taskView());
        StringBuilder businessBuilder = new StringBuilder(business);
        for (PendingCard card : adjusted.pendingCards()) {
            if (businessBuilder.length() > 0) {
                businessBuilder.append('\n');
            }
            businessBuilder.append("[pending] ").append(card.id()).append('|')
                    .append(card.type()).append('|').append(card.status().name());
        }
        long pendingBoundary = pendingTurnBoundary(sortedTurns(adjusted), adjusted);
        List<String> delta = new ArrayList<>();
        for (TurnFact turn : covered) {
            if (turn.turnSeq() >= pendingBoundary) {
                continue;
            }
            for (MessageFact message : sortedMessages(turn)) {
                for (PartFact part : sortedParts(message)) {
                    if (REASONING_KIND.equals(part.kind())) {
                        continue;
                    }
                    delta.add("turn=" + turn.turnId() + " role=" + message.role()
                            + " part=" + part.partId() + " kind=" + part.kind() + "\n"
                            + StringUtils.defaultString(part.payload()));
                }
            }
        }
        return new SummaryRequest(StringUtils.defaultString(adjusted.systemRules()), adjusted.tools(),
                businessBuilder.toString(), previousSummary, delta, SUMMARY_TAIL_INSTRUCTION);
    }

    public static long pendingTurnBoundary(List<TurnFact> turns, ProjectionInput input) {
        Set<String> pendingIds = pendingTurnIds(input);
        long boundary = Long.MAX_VALUE;
        for (TurnFact turn : turns) {
            if (pendingIds.contains(turn.turnId())) {
                boundary = Math.min(boundary, turn.turnSeq());
            }
        }
        return boundary;
    }

    private static Set<String> pendingTurnIds(ProjectionInput input) {
        Set<String> pendingIds = new HashSet<>(input.pendingTurnIds());
        for (PendingCard card : input.pendingCards()) {
            if (StringUtils.isNotBlank(card.turnId())) {
                pendingIds.add(card.turnId());
            }
        }
        return pendingIds;
    }

    /**
     * 保护边界：最新完整闭合轮（若无闭合轮则最早 pending 轮）及其后所有轮次不得被步骤 1/摘要裁剪。
     */
    public static long protectedTurnBoundary(List<TurnFact> turns, ProjectionInput input) {
        long boundary = pendingTurnBoundary(turns, input);
        long latestClosed = Long.MIN_VALUE;
        for (TurnFact turn : turns) {
            if (turn.turnSeq() < boundary) {
                latestClosed = Math.max(latestClosed, turn.turnSeq());
            }
        }
        return latestClosed == Long.MIN_VALUE ? boundary : latestClosed;
    }

    /**
     * 投影与压缩共用的结构完整性校验：闭合历史 tool_call/tool_result 双向且相邻配对；
     * 退出非 canonical reasoning part；pending 轮允许未配对原始 call（不进入投影/摘要），
     * 但仍拒绝孤儿 result、跨轮配对与交错配对。返回 null 表示通过。
     */
    public static String findIntegrityViolation(ProjectionInput input) {
        List<TurnFact> turns = sortedTurns(input);
        Set<String> pendingIds = pendingTurnIds(input);
        for (TurnFact turn : turns) {
            String error = validateTurnStructure(turn, !pendingIds.contains(turn.turnId()));
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    private static String validateTurnStructure(TurnFact turn, boolean requireAllCallsPaired) {
        List<MessageFact> messages = sortedMessages(turn);
        Map<String, CallRef> calls = new LinkedHashMap<>();
        Map<String, ResultRef> results = new LinkedHashMap<>();
        for (int index = 0; index < messages.size(); index++) {
            String error = collectMessageStructure(turn, index, messages.get(index), calls, results);
            if (error != null) {
                return error;
            }
        }
        return validateTurnPairings(calls, results, requireAllCallsPaired);
    }

    private static String collectMessageStructure(TurnFact turn, int index, MessageFact message,
                                                  Map<String, CallRef> calls, Map<String, ResultRef> results) {
        List<PartFact> parts = sortedParts(message);
        List<PartFact> callParts = new ArrayList<>();
        List<PartFact> resultParts = new ArrayList<>();
        for (PartFact part : parts) {
            if (REASONING_KIND.equals(part.kind())) {
                return "non-canonical reasoning part turnId=" + turn.turnId() + " messageId="
                        + message.messageId() + " partId=" + part.partId();
            }
            if (TOOL_CALL.equals(part.kind())) {
                callParts.add(part);
            } else if (TOOL_RESULT.equals(part.kind()) || ARTIFACT_REF.equals(part.kind())) {
                resultParts.add(part);
            }
        }
        if (callParts.size() > 1) {
            return "multiple tool_call parts in message turnId=" + turn.turnId()
                    + " messageId=" + message.messageId();
        }
        if (resultParts.size() > 1) {
            return "multiple tool_result parts in message turnId=" + turn.turnId()
                    + " messageId=" + message.messageId();
        }
        if (callParts.size() == 1) {
            String error = registerCall(index, message, parts, callParts.getFirst(), calls);
            if (error != null) {
                return error;
            }
        }
        if (resultParts.size() == 1) {
            return registerResult(index, message, parts, resultParts.getFirst(), results);
        }
        return null;
    }

    private static String registerCall(int index, MessageFact message, List<PartFact> parts, PartFact callPart,
                                       Map<String, CallRef> calls) {
        if (!Strings.CI.equals("assistant", message.role())) {
            return "canonical tool_call must be hosted by assistant messageId=" + message.messageId();
        }
        if (!TOOL_CALL.equals(parts.getLast().kind())) {
            return "tool_call must be the last part of its message messageId=" + message.messageId();
        }
        String modelId = modelToolCallId(message);
        if (modelId == null) {
            return "canonical tool_call missing model toolCallId messageId=" + message.messageId();
        }
        CallRef previous = calls.putIfAbsent(callPart.partId(),
                new CallRef(index, modelId, message.messageId()));
        if (previous != null) {
            return "duplicate tool_call partId=" + callPart.partId();
        }
        return null;
    }

    private static String registerResult(int index, MessageFact message, List<PartFact> parts,
                                         PartFact resultPart, Map<String, ResultRef> results) {
        if (!Strings.CI.equals("tool", message.role())) {
            return "canonical tool_result must be an independent tool message messageId="
                    + message.messageId();
        }
        if (parts.size() != 1) {
            return "tool result message must contain exactly one part messageId=" + message.messageId();
        }
        String modelId = modelToolCallId(message);
        if (modelId == null) {
            return "canonical tool_result missing model toolCallId messageId=" + message.messageId();
        }
        ResultRef previous = results.putIfAbsent(resultPart.partId(),
                new ResultRef(index, modelId, message.messageId()));
        if (previous != null) {
            return "duplicate tool_result partId=" + resultPart.partId();
        }
        return null;
    }

    private static String validateTurnPairings(Map<String, CallRef> calls, Map<String, ResultRef> results,
                                               boolean requireAllCallsPaired) {
        for (Map.Entry<String, ResultRef> entry : results.entrySet()) {
            CallRef call = calls.get(entry.getKey());
            ResultRef result = entry.getValue();
            if (call == null) {
                return "canonical tool_result missing paired tool_call partId=" + entry.getKey()
                        + " messageId=" + result.messageId();
            }
            if (!Objects.equals(call.modelId(), result.modelId())) {
                return "canonical tool_call/tool_result toolCallId mismatch call=" + call.modelId()
                        + " result=" + result.modelId();
            }
            if (result.messageIndex() != call.messageIndex() + 1) {
                return "canonical tool_call/tool_result must be adjacent partId=" + entry.getKey();
            }
        }
        if (!requireAllCallsPaired) {
            return null;
        }
        for (Map.Entry<String, CallRef> entry : calls.entrySet()) {
            if (!results.containsKey(entry.getKey())) {
                return "closed history tool_call missing paired tool_result partId=" + entry.getKey();
            }
        }
        return null;
    }

    private static String modelToolCallId(MessageFact message) {
        Object value = message.metadata() == null ? null
                : message.metadata().get(MessageTurnFactAdapter.TOOL_CALL_ID_KEY);
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            return text;
        }
        return null;
    }

    private record CallRef(int messageIndex, String modelId, String messageId) {
    }

    private record ResultRef(int messageIndex, String modelId, String messageId) {
    }

    private record ReasoningSnapshot(String turnId, String messageId, boolean present, Object value) {
    }

    private static List<ReasoningSnapshot> reasoningSnapshot(List<TurnFact> turns) {
        List<TurnFact> orderedTurns = new ArrayList<>(turns);
        orderedTurns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        List<ReasoningSnapshot> snapshots = new ArrayList<>();
        for (TurnFact turn : orderedTurns) {
            for (MessageFact message : sortedMessages(turn)) {
                boolean present = message.metadata() != null && message.metadata().containsKey("reasoningContent");
                Object value = present ? message.metadata().get("reasoningContent") : null;
                snapshots.add(new ReasoningSnapshot(turn.turnId(), message.messageId(), present, value));
            }
        }
        return snapshots;
    }

    private static String viewPayload(ProjectionInput input, ToolResultView view) {
        for (TurnFact turn : sortedTurns(input)) {
            for (MessageFact message : turn.messages()) {
                for (PartFact part : message.parts()) {
                    if (TOOL_RESULT.equals(part.kind()) && part.partId().equals(view.toolCallId())) {
                        return part.payload();
                    }
                }
            }
        }
        return null;
    }

    private static ToolResultView findView(List<ToolResultView> views, String turnId, String toolCallId) {
        for (ToolResultView view : views) {
            if (toolCallId.equals(view.toolCallId()) && turnId.equals(view.turnId())) {
                return view;
            }
        }
        return null;
    }

    private static String firstNonBlank(String primary, String fallback) {
        return StringUtils.isNotBlank(primary) ? primary : StringUtils.defaultString(fallback);
    }

    private static String payload(PartFact part) {
        return StringUtils.defaultString(part.payload());
    }

    private static List<TurnFact> sortedTurns(ProjectionInput input) {
        List<TurnFact> turns = new ArrayList<>(input.turns());
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        return turns;
    }

    private static List<MessageFact> sortedMessages(TurnFact turn) {
        List<MessageFact> messages = new ArrayList<>(turn.messages());
        messages.sort(Comparator.comparingLong(MessageFact::messageSeq));
        return messages;
    }

    private static List<PartFact> sortedParts(MessageFact message) {
        List<PartFact> parts = new ArrayList<>(message.parts());
        parts.sort(Comparator.comparingInt(PartFact::partSeq));
        return parts;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
