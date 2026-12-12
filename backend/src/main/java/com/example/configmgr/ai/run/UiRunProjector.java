package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.jackson.JsonValues;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 一轮对话的<b>唯一 UI 投影</b>。
 *
 * <p>它同时服务三条消费面：SSE 帧侧（transcript 段归属/内容对账）、UI 恢复快照
 * （{@link #snapshot(long, long, long)}）与后续终态 outbox —— 三者读的是同一份状态，
 * 不允许再维护"另一份时间线"。帧侧的段顺序、段文本、工具段 id 与快照的 {@code parts} 完全同源；
 * 归档重建与实时帧走同一套 {@link #recordFrame(Map, long)} 消费规则。
 *
 * <p><b>线程口径</b>：记录与读取都由 {@link SseChatEmitter} 在同一把 {@code emitLock} 内完成
 * （投影写入只在帧归档成功后发生）；本类不再持锁，避免出现第二把锁与锁序。
 */
public final class UiRunProjector {

    /**
     * 一个展示段（正文/思考/工具）。字段可变的原因只有两个：条目归属在写历史时才认领、
     * 段时刻随帧推进；除此之外不做原地改写。
     */
    static final class TranscriptSegment {

        final String kind;

        final StringBuilder text;

        final String toolCallId;

        long seq;

        String entryId;

        Long startedAt;

        Long endedAt;

        Long lastFrameAt;

        boolean messageBoundary;

        TranscriptSegment(String kind, String text, String toolCallId, long seq, String entryId) {
            this.kind = kind;
            this.text = text == null ? null : new StringBuilder(text);
            this.toolCallId = toolCallId;
            this.seq = seq;
            this.entryId = entryId;
        }

    }

    /**
     * 工具段的业务事实：由 {@code tool_start}/{@code *_request}/{@code *_result} 帧推进。
     */
    private static final class ToolState {

        private String name;

        private String kind;

        private String args;

        private String result;

        private boolean executed;

        private Map<String, Object> preflight;

        private String status;

        private String outcome;

        private String code;

    }

    /**
     * 一条待决条目的投影状态；决策相关字段全部来自 {@code TranscriptEntries.toolCallState}，
     * 执行/请求事实来自条目本身或对应结果帧。
     */
    private static final class PendingState {

        private final int batchIndex;

        private final String toolCallId;

        private String name;

        private String kind;

        private String args;

        private String status;

        private boolean req;

        private String decision;

        private Long decidedAt;

        private String submittedValues;

        private String outcome;

        private String code;

        private String result;

        private Map<String, Object> preflight;

        private boolean executed;

        private String executedBy;

        private long claimedAtMs;

        private long claimedEpoch;

        private Long expiresAt;

        private boolean irreversible;

        private boolean hitl;

        private String claimantId;

        private PendingState(int batchIndex, String toolCallId) {
            this.batchIndex = batchIndex;
            this.toolCallId = toolCallId;
        }

    }

    private final String runId;

    /**
     * 唯一时间线：实时帧与归档重建都只追加到这里。
     */
    private final List<TranscriptSegment> transcriptTimeline = new ArrayList<>();

    private final Map<String, ToolState> tools = new LinkedHashMap<>();

    /**
     * 待决条目投影（插入序 = 挂起公告/首次出现顺序）。
     */
    private final Map<String, PendingState> pendings = new LinkedHashMap<>();

    private int nextBatchIndex;

    private String sessionId;

    private long snapshotVersion;

    private long coveredSeq;

    private String status = RunSnapshot.RUNNING;

    private UiRunSnapshot.Terminal terminal;

    public UiRunProjector(String runId) {
        this.runId = runId;
    }

    public String runId() {
        return this.runId;
    }

    /**
     * 以权威快照为底重建投影：段、待决回执、工具事实、版本、覆盖序号、状态与终态全部来自快照本身。
     *
     * @param snapshot 权威恢复快照
     */
    public void hydrate(UiRunSnapshot snapshot) {
        this.transcriptTimeline.clear();
        this.tools.clear();
        this.pendings.clear();
        this.sessionId = snapshot.sessionId();
        this.snapshotVersion = snapshot.snapshotVersion();
        this.coveredSeq = snapshot.coveredSeq();
        this.status = defaultIfNull(snapshot.status(), RunSnapshot.RUNNING);
        this.terminal = snapshot.terminal();
        hydrateParts(snapshot.parts());
        this.nextBatchIndex = hydratePendings(snapshot.pending()) + 1;
    }

    private void hydrateParts(List<UiRunSnapshot.Part> parts) {
        for (UiRunSnapshot.Part part : parts) {
            if (part == null) {
                continue;
            }
            TranscriptSegment segment = new TranscriptSegment(part.kind(), part.text(), part.toolCallId(),
                    part.seq(), part.entryId());
            segment.startedAt = part.startedAt();
            segment.endedAt = part.endedAt();
            segment.lastFrameAt = part.lastFrameAt();
            segment.messageBoundary = part.messageBoundary();
            this.transcriptTimeline.add(segment);
            if (part.tool() != null && StringUtils.isNotBlank(part.toolCallId())) {
                this.tools.put(part.toolCallId(), toolStateOf(part.tool()));
            }
        }
    }

    private int hydratePendings(List<UiRunSnapshot.Pending> pendings) {
        int maxBatchIndex = -1;
        for (UiRunSnapshot.Pending pending : pendings) {
            if (pending == null || StringUtils.isBlank(pending.toolCallId())) {
                continue;
            }
            PendingState state = hydratePending(pending);
            this.pendings.put(pending.toolCallId(), state);
            maxBatchIndex = Math.max(maxBatchIndex, pending.batchIndex());
            mergeToolFromPending(pending, state);
        }
        return maxBatchIndex;
    }

    private static PendingState hydratePending(UiRunSnapshot.Pending pending) {
        PendingState state = new PendingState(pending.batchIndex(), pending.toolCallId());
        state.name = pending.name();
        state.kind = pending.kind();
        state.args = pending.args();
        state.status = pending.status();
        state.req = pending.req();
        state.decision = pending.decision();
        state.decidedAt = pending.decidedAt();
        state.submittedValues = pending.submittedValues();
        state.outcome = pending.outcome();
        state.code = pending.code();
        state.result = pending.result();
        state.preflight = pending.preflight();
        state.executed = pending.executed();
        state.executedBy = pending.executedBy();
        state.claimedAtMs = pending.claimedAtMs();
        state.claimedEpoch = pending.claimedEpoch();
        state.expiresAt = pending.expiresAt();
        state.irreversible = pending.irreversible();
        state.hitl = pending.hitl();
        state.claimantId = pending.claimantId();
        return state;
    }

    private static ToolState toolStateOf(UiRunSnapshot.Tool tool) {
        ToolState state = new ToolState();
        state.name = tool.name();
        state.kind = tool.kind();
        state.args = tool.args();
        state.result = tool.result();
        state.executed = tool.executed();
        state.preflight = tool.preflight();
        state.status = tool.status();
        state.outcome = tool.outcome();
        state.code = tool.code();
        return state;
    }

    private void mergeToolFromPending(UiRunSnapshot.Pending pending, PendingState state) {
        ToolState tool = this.tools.computeIfAbsent(pending.toolCallId(), ignored -> new ToolState());
        tool.name = defaultIfNull(tool.name, state.name);
        tool.kind = defaultIfNull(tool.kind, state.kind);
        tool.args = defaultIfNull(tool.args, state.args);
        tool.result = defaultIfNull(tool.result, state.result);
        tool.executed = tool.executed || state.executed;
        if (tool.preflight == null) {
            tool.preflight = state.preflight;
        }
        tool.status = defaultIfNull(tool.status, state.status);
        tool.outcome = defaultIfNull(tool.outcome, state.outcome);
        tool.code = defaultIfNull(tool.code, state.code);
    }

    /**
     * 复制当前投影：候选快照在副本上应用当前帧与 pending 更新，归档失败时实际投影不受污染。
     */
    public UiRunProjector copy() {
        UiRunProjector clone = new UiRunProjector(this.runId);
        clone.hydrate(snapshot(0L, 0L, 0L));
        return clone;
    }

    /**
     * 用候选投影整体替换当前投影（同一份时间线引用，读取方不会看到半更新状态）。
     */
    public void adopt(UiRunProjector source) {
        if (source == this) {
            return;
        }
        this.transcriptTimeline.clear();
        this.transcriptTimeline.addAll(source.transcriptTimeline);
        this.tools.clear();
        this.tools.putAll(source.tools);
        this.pendings.clear();
        this.pendings.putAll(source.pendings);
        this.nextBatchIndex = source.nextBatchIndex;
        this.sessionId = source.sessionId;
        this.snapshotVersion = source.snapshotVersion;
        this.coveredSeq = source.coveredSeq;
        this.status = source.status;
        this.terminal = source.terminal;
    }

    /**
     * 把候选快照里的号占位替换为最终归档号（段序号与覆盖序号同源）。
     */
    public void rebaseSeq(long placeholderSeq, long finalSeq) {
        if (placeholderSeq == finalSeq) {
            return;
        }
        if (this.coveredSeq == placeholderSeq) {
            this.coveredSeq = finalSeq;
        }
        for (TranscriptSegment segment : this.transcriptTimeline) {
            if (segment.seq == placeholderSeq) {
                segment.seq = finalSeq;
            }
        }
    }

    /**
     * 实时时间线（与快照 {@code parts} 同源）。包内可见：只给同包的写出器/投影读口。
     */
    List<TranscriptSegment> transcriptTimeline() {
        return this.transcriptTimeline;
    }

    /**
     * 认领段的 transcript 条目归属（唯一写入口：写出器不得直接改段字段）。
     */
    static void claimEntry(TranscriptSegment segment, String entryId) {
        if (segment != null && entryId != null) {
            segment.entryId = entryId;
        }
    }

    /**
     * 归档重建时把本地已认领的归属补到同序同型段上（不再直接写归档段字段）。
     */
    static void copyEntryIfAbsent(TranscriptSegment target, TranscriptSegment source) {
        if (target != null && source != null && target.entryId == null && source.entryId != null) {
            target.entryId = source.entryId;
        }
    }

    /**
     * 记录一条<b>已落档</b>的业务帧：推进段、工具事实、待决事实、覆盖序号与快照版本。
     *
     * <p>归档重建（快照 + Stream 尾部）走同一方法，因此 {@code suspended}/{@code tool_*} 的工具与
     * 待决事实与实时路径同源。
     *
     * @param frame 帧体（含 {@code type}/{@code atMs} 与类型相关键）
     * @param seq   该帧的业务序号（&gt; 0）
     */
    public void recordFrame(Map<String, Object> frame, long seq) {
        if (frame == null || seq <= 0L) {
            return;
        }
        String type = String.valueOf(frame.get("type"));
        recordTranscriptFrameInto(this.transcriptTimeline, frame, seq);
        recordToolFrame(type, frame);
        recordRunFrame(type, frame);
        this.snapshotVersion++;
        if (seq > this.coveredSeq) {
            this.coveredSeq = seq;
        }
    }

    /**
     * 记录一条待决条目（条目对象是决策/回执的权威来源）。
     *
     * <p>结果事实只由结果帧写入：已终结的投影不再接受滞后条目的 {@code result} 与到期时刻，
     * 首个终态之后 {@code Pending.result} 与 {@code Tool.result} 一起冻结。
     */
    public void recordPending(PendingToolCall pending) {
        if (pending == null || StringUtils.isBlank(pending.getToolCallId())) {
            return;
        }
        String toolCallId = pending.getToolCallId();
        PendingState state = pendingState(toolCallId);
        boolean settledBefore = isTerminal(state.status);
        state.name = defaultIfNull(pending.getName(), state.name);
        state.kind = defaultIfNull(pending.getKind(), state.kind);
        state.args = defaultIfNull(pending.getArguments(), state.args);
        state.req = state.req || BooleanUtils.isTrue(pending.getReq());
        if (!settledBefore) {
            state.executedBy = defaultIfNull(pending.getExecutedBy(), state.executedBy);
            // 认领者是单调事实：旧投影/滞后条目不得把已认领的 claimant 清空。
            state.claimantId = defaultIfNull(pending.getClaimantId(), state.claimantId);
            state.expiresAt = laterExpiresAt(state.expiresAt, pending.getExpiresAt());
        }
        state.executed = state.executed || pending.isExecuted();
        state.claimedAtMs = Math.max(state.claimedAtMs, pending.getClaimedAtMs());
        state.claimedEpoch = Math.max(state.claimedEpoch, pending.getClaimedEpoch());
        state.irreversible = state.irreversible || pending.isIrreversible();
        state.hitl = state.hitl || pending.isHitl();
        String settledStatus = TranscriptEntries.settledStatus(pending, null);
        Map<String, Object> canonical = TranscriptEntries.toolCallState(pending, settledStatus);
        mergeCanonical(state, canonical);
        ToolState tool = this.tools.computeIfAbsent(toolCallId, ignored -> new ToolState());
        tool.name = defaultIfNull(pending.getName(), tool.name);
        tool.kind = defaultIfNull(pending.getKind(), tool.kind);
        tool.args = defaultIfNull(pending.getArguments(), tool.args);
        tool.executed = pending.isExecuted() || tool.executed;
        syncToolStatus(tool, state.status);
        syncPendingFromTool(state, tool, settledBefore);
        this.snapshotVersion++;
    }

    /**
     * 结果帧先于条目到达时，条目建立后必须从权威 Tool 补齐结果事实（与 Tool 同源）。
     *
     * <p>结果帧已先终结 Tool、而本条目在本次记录前仍非终态时，Tool 的首个终态结果事实
     * （{@code result}/{@code outcome}/{@code code}，含 {@code null} 清旧码）覆盖滞后 canonical；
     * 早已终结的条目保持自己的首个终态，不再改写。
     */
    private static void syncPendingFromTool(PendingState pending, ToolState tool, boolean settledBefore) {
        if (settledBefore) {
            return;
        }
        boolean toolTerminal = isTerminal(tool.status);
        if (toolTerminal) {
            pending.result = tool.result;
            pending.outcome = tool.outcome;
            pending.code = tool.code;
            pending.executed = pending.executed || tool.executed;
            pending.status = tool.status;
            return;
        }
        pending.result = defaultIfNull(pending.result, tool.result);
        pending.outcome = defaultIfNull(pending.outcome, tool.outcome);
        pending.code = defaultIfNull(pending.code, tool.code);
        pending.executed = pending.executed || tool.executed;
    }

    /**
     * 按挂起公告顺序记录整批待决条目（顺序即模型给出的顺序）。
     */
    public void recordPendings(List<PendingToolCall> batch) {
        if (CollectionUtils.isEmpty(batch)) {
            return;
        }
        for (PendingToolCall pending : batch) {
            recordPending(pending);
        }
    }

    private PendingState pendingState(String toolCallId) {
        return this.pendings.computeIfAbsent(toolCallId,
                id -> new PendingState(this.nextBatchIndex++, id));
    }

    /**
     * 合并条目权威状态：已终结的投影只认首个终态，滞后 canonical 的结局、码、决策与回执一律不覆盖。
     */
    private static void mergeCanonical(PendingState state, Map<String, Object> canonical) {
        boolean settled = isTerminal(state.status);
        String nextStatus = stringOf(canonical.get("status"));
        if (nextStatus != null && !isStatusRegression(state.status, nextStatus)) {
            state.status = nextStatus;
        }
        if (settled) {
            return;
        }
        String nextDecision = stringOf(canonical.get("decision"));
        if (nextDecision != null) {
            state.decision = nextDecision;
        }
        Long nextDecidedAt = longOf(canonical.get("decidedAt"));
        if (nextDecidedAt != null) {
            state.decidedAt = nextDecidedAt;
        }
        String nextSubmittedValues = stringOf(canonical.get("submittedValues"));
        if (nextSubmittedValues != null) {
            state.submittedValues = nextSubmittedValues;
        }
        String nextOutcome = stringOf(canonical.get("outcome"));
        if (nextOutcome != null) {
            state.outcome = nextOutcome;
        }
        String nextCode = stringOf(canonical.get("code"));
        if (nextCode != null) {
            state.code = nextCode;
        }
        MapRead nextPreflight = mapOf(canonical.get("preflight"));
        if (nextPreflight.isPresent()) {
            state.preflight = nextPreflight.map();
        }
    }

    /**
     * 终止态之间不得互相改写：首个终态获胜；PENDING/APPROVED 仍可正常推进。
     */
    private static boolean isStatusRegression(String current, String next) {
        if (current == null) {
            return false;
        }
        int currentRank = statusRank(current);
        if (currentRank == 2) {
            return true;
        }
        return statusRank(next) < currentRank;
    }

    private static int statusRank(String status) {
        if (status == null || Objects.equals(PendingToolCall.PENDING, status)) {
            return 0;
        }
        return Objects.equals(PendingToolCall.APPROVED, status) ? 1 : 2;
    }

    /**
     * 终结态判定（与 {@link #statusRank(String)} 同一口径）：PENDING/APPROVED 之外即已终结。
     */
    private static boolean isTerminal(String status) {
        return statusRank(status) == 2;
    }

    /**
     * 未决时到期时刻取各来源最大值：滞后条目不得缩短已投影期限，重新下发只能延长；
     * 已终结的投影由调用方跳过本方法，期限随结果事实一起冻结。
     */
    private static Long laterExpiresAt(Long current, Long candidate) {
        if (candidate == null) {
            return current;
        }
        return current == null ? candidate : Math.max(current, candidate);
    }

    /**
     * Tool 段状态与 Pending 同源同步（同一防回退口径；首个终态获胜）。
     */
    private static void syncToolStatus(ToolState tool, String status) {
        if (status != null && !isStatusRegression(tool.status, status)) {
            tool.status = status;
        }
    }

    private void recordSuspendedPendings(Map<String, Object> frame) {
        if (!(frame.get("toolCalls") instanceof List<?> calls)) {
            return;
        }
        for (Object raw : calls) {
            if (!(raw instanceof Map<?, ?> call)) {
                continue;
            }
            String toolCallId = stringOf(call.get("toolCallId"));
            if (StringUtils.isBlank(toolCallId)) {
                continue;
            }
            PendingState state = pendingState(toolCallId);
            boolean settled = isTerminal(state.status);
            state.name = defaultIfNull(stringOf(call.get("name")), state.name);
            state.kind = defaultIfNull(stringOf(call.get("kind")), state.kind);
            state.args = defaultIfNull(stringOf(call.get("arguments")), state.args);
            String suspendedStatus = stringOf(call.get("status"));
            if (suspendedStatus != null && !isStatusRegression(state.status, suspendedStatus)) {
                state.status = suspendedStatus;
            }
            if (!settled) {
                state.outcome = defaultIfNull(stringOf(call.get("outcome")), state.outcome);
                state.code = defaultIfNull(stringOf(call.get("code")), state.code);
                state.result = defaultIfNull(stringOf(call.get("resultText")), state.result);
                state.executedBy = defaultIfNull(stringOf(call.get("executedBy")), state.executedBy);
                state.expiresAt = laterExpiresAt(state.expiresAt, longOf(call.get("expiresAt")));
            }
            state.executed = Objects.equals(Boolean.TRUE, call.get("executed")) || state.executed;
            state.claimedAtMs = Math.max(state.claimedAtMs, longOf(call.get("claimedAtMs"), 0L));
            state.claimedEpoch = Math.max(state.claimedEpoch, longOf(call.get("claimedEpoch"), 0L));
            state.req = Objects.equals(Boolean.TRUE, call.get("req")) || state.req;
            state.irreversible = Objects.equals(Boolean.TRUE, call.get("irreversible")) || state.irreversible;
            MapRead preflight = mapOf(call.get("preflight"));
            if (preflight.isPresent()) {
                state.preflight = preflight.map();
            }
            ToolState tool = this.tools.computeIfAbsent(toolCallId, ignored -> new ToolState());
            tool.name = defaultIfNull(state.name, tool.name);
            tool.kind = defaultIfNull(state.kind, tool.kind);
            tool.args = defaultIfNull(state.args, tool.args);
            syncToolStatus(tool, state.status);
        }
    }

    private void recordToolFrame(String type, Map<String, Object> frame) {
        if (Objects.equals("suspended", type)) {
            recordSuspendedPendings(frame);
            return;
        }
        String toolCallId = frame.get("toolCallId") instanceof String value ? value : null;
        if (StringUtils.isBlank(toolCallId)) {
            return;
        }
        ToolState tool = this.tools.computeIfAbsent(toolCallId, ignored -> new ToolState());
        PendingState pending = this.pendings.get(toolCallId);
        applyToolIdentity(tool, frame);
        switch (type) {
            case "tool_start", "confirm_request", "frontend_tool_request" -> recordToolRequest(tool, toolCallId, frame);
            case "confirm_decision" -> applyConfirmDecision(tool, pending, frame);
            case "tool_result", "frontend_tool_result" -> applyToolResult(tool, pending, frame);
            default -> {
            }
        }
    }

    private static void applyToolIdentity(ToolState tool, Map<String, Object> frame) {
        if (frame.get("name") instanceof String name) {
            tool.name = name;
        }
        if (frame.get("kind") instanceof String kind) {
            tool.kind = kind;
        }
    }

    /**
     * 建立最小待决态并同步参数/预检；已终结的投影不再延长到期时刻。
     */
    private void recordToolRequest(ToolState tool, String toolCallId, Map<String, Object> frame) {
        PendingState minimal = pendingState(toolCallId);
        minimal.name = defaultIfNull(tool.name, minimal.name);
        minimal.kind = defaultIfNull(tool.kind, minimal.kind);
        if (frame.get("args") instanceof String args) {
            tool.args = args;
            minimal.args = args;
        }
        if (minimal.status == null) {
            minimal.status = PendingToolCall.PENDING;
        }
        syncToolStatus(tool, minimal.status);
        if (!isTerminal(minimal.status)) {
            minimal.expiresAt = laterExpiresAt(minimal.expiresAt, longOf(frame.get("expiresAt")));
        }
        MapRead preflight = mapOf(frame.get("preflight"));
        if (preflight.isPresent()) {
            tool.preflight = preflight.map();
            minimal.preflight = preflight.map();
        }
    }

    /**
     * 只对仍非终态的待决条目应用决策、状态与决策时刻；迟到帧仍推进覆盖序号，
     * 但不得改写首个终态回执。
     */
    private static void applyConfirmDecision(ToolState tool, PendingState pending, Map<String, Object> frame) {
        if (pending == null || isTerminal(pending.status)) {
            return;
        }
        pending.decision = defaultIfNull(stringOf(frame.get("decision")), pending.decision);
        String decidedStatus = stringOf(frame.get("status"));
        if (decidedStatus != null && !isStatusRegression(pending.status, decidedStatus)) {
            pending.status = decidedStatus;
        }
        syncToolStatus(tool, pending.status);
        if (pending.decision != null && pending.decidedAt == null) {
            pending.decidedAt = JsonValues.longValue(frame.get("atMs"));
        }
    }

    /**
     * 首个终态后整帧不应用；结果原文、结局、码、执行事实与待决条目同帧收敛。
     */
    private static void applyToolResult(ToolState tool, PendingState pending, Map<String, Object> frame) {
        if (isTerminal(tool.status)) {
            return;
        }
        String resultStatus = stringOf(frame.get("status"));
        if (resultStatus != null && isStatusRegression(tool.status, resultStatus)) {
            return;
        }
        if (frame.get("result") instanceof String result) {
            tool.result = result;
        }
        if (frame.get("outcome") instanceof String outcome) {
            tool.outcome = outcome;
        }
        boolean okResult = ToolOutcome.fromWire(stringOf(frame.get("outcome"))) == ToolOutcome.OK;
        String resultCode = stringOf(frame.get("code"));
        if (okResult || resultCode != null) {
            tool.code = resultCode;
        }
        boolean executedEvidence = isEvidenceExecuted(frame);
        tool.executed = executedEvidence || tool.executed;
        if (executedEvidence && (tool.status == null || Objects.equals(PendingToolCall.PENDING, tool.status)
                || Objects.equals(PendingToolCall.APPROVED, tool.status))) {
            tool.status = PendingToolCall.EXECUTED;
        } else {
            syncToolStatus(tool, resultStatus);
        }
        MapRead preflight = mapOf(frame.get("preflight"));
        if (preflight.isPresent()) {
            tool.preflight = preflight.map();
        }
        if (pending != null) {
            convergePendingFromResult(pending, frame);
        }
    }

    /**
     * {@code tool_result} 同步收敛待决条目：执行事实、结局与状态不落后于工具段。
     *
     * <p>结果原文与 {@code Tool.result} 取自同一帧同一字段，首个终态后两处一起锁定。
     * 已执行证据只有两种：结果帧声明 {@code executed=true}，或结局为 {@code ok}。
     * {@code unknown/blocked/skipped} 等不得把条目提升为 {@code EXECUTED}（保持业务原状态）。
     */
    private static void convergePendingFromResult(PendingState pending, Map<String, Object> frame) {
        if (isTerminal(pending.status)) {
            return;
        }
        String status = stringOf(frame.get("status"));
        if (status != null && isStatusRegression(pending.status, status)) {
            return;
        }
        if (frame.get("result") instanceof String result) {
            pending.result = result;
        }
        boolean executedEvidence = isEvidenceExecuted(frame);
        pending.executed = executedEvidence || pending.executed;
        String outcome = stringOf(frame.get("outcome"));
        if (outcome != null) {
            pending.outcome = outcome;
        }
        String code = stringOf(frame.get("code"));
        boolean okOutcome = ToolOutcome.fromWire(outcome) == ToolOutcome.OK;
        if (okOutcome) {
            pending.code = code;
        } else if (code != null) {
            pending.code = code;
        }
        if (frame.get("executedBy") instanceof String executedBy) {
            pending.executedBy = executedBy;
        }
        if (executedEvidence && (Objects.equals(PendingToolCall.PENDING, pending.status)
                || Objects.equals(PendingToolCall.APPROVED, pending.status))) {
            pending.status = PendingToolCall.EXECUTED;
        } else if (status != null) {
            pending.status = status;
        }
    }

    /**
     * 已执行证据：帧显式 {@code executed=true}，或结局为 {@code ok}。其余结局一律不算。
     */
    private static boolean isEvidenceExecuted(Map<String, Object> frame) {
        if (Objects.equals(Boolean.TRUE, frame.get("executed"))) {
            return true;
        }
        return ToolOutcome.fromWire(stringOf(frame.get("outcome"))) == ToolOutcome.OK;
    }

    private void recordRunFrame(String type, Map<String, Object> frame) {
        if (this.terminal != null) {
            return;
        }
        switch (type) {
            case "start" -> {
                if (frame.get("sessionId") instanceof String value) {
                    this.sessionId = value;
                }
                this.status = RunSnapshot.RUNNING;
            }
            case "suspended" -> this.status = RunSnapshot.SUSPENDED;
            case "done" -> {
                boolean cancelled = Objects.equals(Boolean.TRUE, frame.get("cancelled"));
                this.status = cancelled ? RunSnapshot.CANCELLED : RunSnapshot.DONE;
                MapRead usage = mapOf(frame.get("usage"));
                this.terminal = new UiRunSnapshot.Terminal("done", cancelled, null, null,
                        stringOf(frame.get("model")), usage.isPresent() ? usage.map() : null);
            }
            case "error" -> {
                this.status = RunSnapshot.FAILED;
                this.terminal = new UiRunSnapshot.Terminal("error", false, stringOf(frame.get("code")),
                        stringOf(frame.get("message")), null, null);
            }
            default -> {
            }
        }
    }

    public String sessionId() {
        return this.sessionId;
    }

    public long snapshotVersion() {
        return this.snapshotVersion;
    }

    public long coveredSeq() {
        return this.coveredSeq;
    }

    public String status() {
        return this.status;
    }

    public UiRunSnapshot.Terminal terminal() {
        return this.terminal;
    }

    /**
     * 物化当前投影：parts 来自唯一时间线，pending 来自待决投影，序号/状态/终态取自本投影。
     *
     * @param runEpoch 物化时的租约 epoch（0 = 无租约）
     * @param tenantId 记录归属租户（0 = 身份不可确认）
     * @param userId   记录归属用户（0 = 身份不可确认）
     */
    public UiRunSnapshot snapshot(long runEpoch, long tenantId, long userId) {
        List<UiRunSnapshot.Part> parts = new ArrayList<>(CollectionUtils.size(this.transcriptTimeline));
        for (TranscriptSegment segment : this.transcriptTimeline) {
            parts.add(toPart(segment));
        }
        List<UiRunSnapshot.Pending> pending = new ArrayList<>(CollectionUtils.size(this.pendings));
        for (PendingState state : this.pendings.values()) {
            pending.add(toPending(state));
        }
        return new UiRunSnapshot(this.runId, this.sessionId, tenantId, userId, runEpoch, this.snapshotVersion,
                this.coveredSeq, this.status, List.copyOf(parts), List.copyOf(pending), this.terminal,
                System.currentTimeMillis());
    }

    private UiRunSnapshot.Part toPart(TranscriptSegment segment) {
        UiRunSnapshot.Tool tool = Objects.equals("tool", segment.kind) ? toTool(segment.toolCallId) : null;
        return new UiRunSnapshot.Part(segment.kind, segment.text == null ? null : segment.text.toString(),
                segment.toolCallId, segment.seq, segment.startedAt, segment.endedAt, segment.lastFrameAt,
                segment.messageBoundary, segment.entryId, tool);
    }

    private UiRunSnapshot.Tool toTool(String toolCallId) {
        ToolState state = this.tools.get(toolCallId);
        if (state == null) {
            return null;
        }
        return new UiRunSnapshot.Tool(state.name, state.kind, state.args, state.result, state.executed,
                state.preflight, state.status, state.outcome, state.code);
    }

    private static UiRunSnapshot.Pending toPending(PendingState state) {
        return new UiRunSnapshot.Pending(state.batchIndex, state.toolCallId, state.name, state.kind, state.args,
                state.status, state.req, state.decision, state.decidedAt, state.submittedValues, state.outcome,
                state.code, state.result, state.preflight, state.executed, state.executedBy, state.claimedAtMs,
                state.claimedEpoch, state.expiresAt, state.irreversible, state.hitl, state.claimantId);
    }

    /**
     * 终态 transcript 投影所需的轮次事实（不读 Stream、不读消息历史）。
     *
     * @param status              终态（DONE / FAILED / CANCELLED）
     * @param errorCode           失败码（成功/取消为 null）
     * @param errorMessage        用户面失败文案（成功/取消为 null）
     * @param unconfirmed         终态不可确认（附加 error 事实）
     * @param requestText         本轮用户输入（空白则不写用户条目）
     * @param turnStartedAtMs     本轮开始时刻
     * @param userTurnStartedAtMs 用户消息时刻
     */
    public record TerminalEntryRequest(String status, String errorCode, String errorMessage, boolean unconfirmed,
                                       String requestText, long turnStartedAtMs, long userTurnStartedAtMs) {
    }

    /**
     * 从<b>唯一投影</b>派生终态 transcript 条目：用户条目 + 按时间线分组的 assistant/tool 条目。
     *
     * <p>同一工具批之前的正文/思考与工具调用合并为一条 assistant 条目（与模型消息形态一致）；
     * 工具结果各自成 {@code tool} 条目。条目顺序严格等于投影时间线顺序，不扫描 Stream。
     */
    public List<TranscriptEntry> terminalEntries(TerminalEntryRequest request) {
        return terminalEntries(request, null);
    }

    /**
     * 同一终态投影，但 {@code stoppedText} 非空且状态为 CANCELLED 时，以<b>权威半截正文</b>覆盖最后
     * 一条 assistant 条目的正文与 text 段：repair 的 outbox/transcript 不得承接成功 accumulator 正文。
     */
    public List<TranscriptEntry> terminalEntries(TerminalEntryRequest request, String stoppedText) {
        List<TranscriptEntry> entries = new ArrayList<>();
        if (request == null) {
            return entries;
        }
        if (StringUtils.isNotBlank(request.requestText())) {
            entries.add(TranscriptEntries.user(this.runId, request.userTurnStartedAtMs(),
                    request.turnStartedAtMs(), request.requestText()));
        }
        int index = 0;
        while (index < CollectionUtils.size(this.transcriptTimeline)) {
            List<TranscriptSegment> content = new ArrayList<>();
            while (index < CollectionUtils.size(this.transcriptTimeline)
                    && !Objects.equals("tool", this.transcriptTimeline.get(index).kind)) {
                content.add(this.transcriptTimeline.get(index++));
            }
            List<TranscriptSegment> tools = new ArrayList<>();
            while (index < CollectionUtils.size(this.transcriptTimeline)
                    && Objects.equals("tool", this.transcriptTimeline.get(index).kind)) {
                tools.add(this.transcriptTimeline.get(index++));
            }
            if (CollectionUtils.isEmpty(tools)) {
                if (CollectionUtils.isNotEmpty(content)) {
                    entries.add(applyTerminal(plainAssistantEntry(content, request.turnStartedAtMs()), request));
                }
            } else {
                entries.add(applyTerminal(toolAssistantEntry(content, tools, request.turnStartedAtMs()), request));
                for (TranscriptSegment tool : tools) {
                    entries.add(toolEntry(tool, request.turnStartedAtMs()));
                }
            }
        }
        if (Objects.equals(RunSnapshot.CANCELLED, request.status()) && StringUtils.isNotBlank(stoppedText)) {
            applyStoppedText(entries, stoppedText);
        }
        return entries;
    }

    /**
     * 用权威停止正文覆盖最后一条 assistant 条目：主 text 与 text 段同步替换，其他段（reasoning/工具）保留。
     */
    private static void applyStoppedText(List<TranscriptEntry> entries, String stoppedText) {
        for (int index = CollectionUtils.size(entries) - 1; index >= 0; index--) {
            TranscriptEntry entry = entries.get(index);
            if (!Objects.equals("assistant", entry.kind())) {
                continue;
            }
            List<TranscriptEntry.SegmentView> segments = entry.segments() == null ? null : entry.segments().stream()
                    .map(segment -> Objects.equals("text", segment.kind())
                            ? new TranscriptEntry.SegmentView(segment.kind(), stoppedText, segment.toolCallId(),
                            segment.seq(), segment.startedAt(), segment.endedAt(), segment.lastFrameAt())
                            : segment)
                    .toList();
            entries.set(index, entry.withContent(stoppedText, entry.reasoning()).withSegments(segments));
            return;
        }
    }

    private TranscriptEntry plainAssistantEntry(List<TranscriptSegment> content, long turnStartedAtMs) {
        String suffix = String.valueOf(content.getFirst().seq);
        return TranscriptEntries.plainAssistant(this.runId, turnStartedAtMs, lastFrameAt(content),
                suffix, textOf(content), reasoningOf(content)).withSegments(segmentViews(content));
    }

    private TranscriptEntry toolAssistantEntry(List<TranscriptSegment> content, List<TranscriptSegment> tools,
                                               long turnStartedAtMs) {
        List<TranscriptEntry.ToolCallView> calls = new ArrayList<>(CollectionUtils.size(tools));
        Map<String, Object> states = new LinkedHashMap<>();
        for (TranscriptSegment tool : tools) {
            ToolState state = this.tools.get(tool.toolCallId);
            PendingState pending = this.pendings.get(tool.toolCallId);
            calls.add(new TranscriptEntry.ToolCallView(tool.toolCallId, "function",
                    state == null ? null : state.name, state == null ? null : state.args));
            states.put(tool.toolCallId, toolCallState(state, pending));
        }
        List<TranscriptSegment> segments = new ArrayList<>(CollectionUtils.size(content) + CollectionUtils.size(tools));
        segments.addAll(content);
        segments.addAll(tools);
        return TranscriptEntries.assistant(this.runId, turnStartedAtMs, lastFrameAt(segments), textOf(content),
                calls, states).withContent(textOf(content), reasoningOf(content)).withSegments(segmentViews(segments));
    }

    private Map<String, Object> toolCallState(ToolState tool, PendingState pending) {
        String status = resolveToolStatus(tool, pending);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", status);
        putToolOutcome(state, tool, pending, status);
        putToolCode(state, tool, pending);
        putToolKind(state, tool, pending);
        putPendingDecision(state, pending);
        putToolPreflight(state, tool, pending);
        return state;
    }

    private static String resolveToolStatus(ToolState tool, PendingState pending) {
        if (pending != null && pending.status != null) {
            return pending.status;
        }
        return tool == null ? PendingToolCall.PENDING : tool.status;
    }

    private static void putToolOutcome(Map<String, Object> state, ToolState tool, PendingState pending,
                                       String status) {
        if (Objects.equals(PendingToolCall.PENDING, status)
                || Objects.equals(PendingToolCall.APPROVED, status)) {
            return;
        }
        String outcome = pending != null && pending.outcome != null ? pending.outcome
                : tool == null ? null : tool.outcome;
        state.put("outcome", StringUtils.defaultIfBlank(outcome, "unknown"));
    }

    private static void putToolCode(Map<String, Object> state, ToolState tool, PendingState pending) {
        String code = pending != null && pending.code != null ? pending.code : tool == null ? null : tool.code;
        if (code != null) {
            state.put("code", code);
        }
    }

    private static void putToolKind(Map<String, Object> state, ToolState tool, PendingState pending) {
        String kind = tool != null && tool.kind != null ? tool.kind : pending == null ? null : pending.kind;
        if (StringUtils.isNotBlank(kind)) {
            state.put("kind", kind);
        }
    }

    private static void putPendingDecision(Map<String, Object> state, PendingState pending) {
        if (pending == null) {
            return;
        }
        if (pending.decision != null) {
            state.put("decision", pending.decision);
        }
        if (pending.decidedAt != null) {
            state.put("decidedAt", pending.decidedAt);
        }
        if (pending.submittedValues != null) {
            state.put("submittedValues", pending.submittedValues);
        }
    }

    private static void putToolPreflight(Map<String, Object> state, ToolState tool, PendingState pending) {
        Map<String, Object> preflight = pending != null && pending.preflight != null ? pending.preflight
                : tool == null ? null : tool.preflight;
        Map<String, Object> display = TranscriptEntries.displayPreflight(preflight);
        if (MapUtils.isNotEmpty(display)) {
            state.put("preflight", display);
        }
    }

    private TranscriptEntry toolEntry(TranscriptSegment segment, long turnStartedAtMs) {
        ToolState tool = this.tools.get(segment.toolCallId);
        PendingState pending = this.pendings.get(segment.toolCallId);
        String status = pending != null && pending.status != null ? pending.status
                : tool == null ? PendingToolCall.PENDING : tool.status;
        return TranscriptEntries.toolTerminal(this.runId, turnStartedAtMs, frameAt(segment), segment.toolCallId,
                tool == null ? null : tool.name, tool == null ? null : tool.kind, status,
                tool == null ? null : tool.result, tool == null ? null : tool.code,
                pending != null && pending.outcome != null ? pending.outcome : tool == null ? null : tool.outcome);
    }

    private TranscriptEntry applyTerminal(TranscriptEntry entry, TerminalEntryRequest request) {
        String status = StringUtils.defaultIfBlank(request.status(), RunSnapshot.RUNNING);
        boolean failed = request.errorCode() != null || Objects.equals(RunSnapshot.FAILED, status);
        String cardKey = failed || request.unconfirmed() ? this.runId : null;
        TranscriptEntry terminal = entry.withOutcome(status, cardKey,
                request.unconfirmed() ? Boolean.TRUE : null, request.errorCode(), request.errorMessage());
        return Objects.equals(RunSnapshot.CANCELLED, status) ? terminal.withStopped(true) : terminal;
    }

    private static String textOf(List<TranscriptSegment> segments) {
        StringBuilder text = new StringBuilder();
        for (TranscriptSegment segment : segments) {
            if (Objects.equals("text", segment.kind) && segment.text != null) {
                text.append(segment.text);
            }
        }
        return text.toString();
    }

    private static String reasoningOf(List<TranscriptSegment> segments) {
        StringBuilder reasoning = new StringBuilder();
        for (TranscriptSegment segment : segments) {
            if (Objects.equals("reasoning", segment.kind) && segment.text != null) {
                reasoning.append(segment.text);
            }
        }
        return reasoning.toString();
    }

    private static long lastFrameAt(List<TranscriptSegment> segments) {
        for (int i = CollectionUtils.size(segments) - 1; i >= 0; i--) {
            long at = frameAt(segments.get(i));
            if (at > 0L) {
                return at;
            }
        }
        return System.currentTimeMillis();
    }

    private static long frameAt(TranscriptSegment segment) {
        if (segment.lastFrameAt != null) {
            return segment.lastFrameAt;
        }
        return segment.startedAt == null ? System.currentTimeMillis() : segment.startedAt;
    }

    private static List<TranscriptEntry.SegmentView> segmentViews(List<TranscriptSegment> segments) {
        List<TranscriptEntry.SegmentView> views = new ArrayList<>(CollectionUtils.size(segments));
        for (TranscriptSegment segment : segments) {
            views.add(new TranscriptEntry.SegmentView(segment.kind,
                    segment.text == null ? null : segment.text.toString(), segment.toolCallId, segment.seq,
                    segment.startedAt, segment.endedAt, segment.lastFrameAt));
        }
        return views;
    }

    /**
     * 帧 → 段。静态形式供"从归档帧重建时间线"复用（同一份投影规则，不写第二套）。
     */
    static void recordTranscriptFrameInto(List<TranscriptSegment> timeline, Map<String, Object> frame, long seq) {
        String type = String.valueOf(frame.get("type"));
        Long atMs = JsonValues.longValue(frame.get("atMs"));
        String kind = frame.get("kind") instanceof String value ? value : null;
        if (isMessageBoundary(type, kind)) {
            markMessageBoundary(timeline, type, kind, atMs);
            return;
        }
        if (Objects.equals("delta", type)) {
            applyDeltaFrame(timeline, frame, kind, seq, atMs);
            return;
        }
        if (Objects.equals("suspended", type) && frame.get("toolCalls") instanceof List<?> calls) {
            addSuspendedToolSegments(timeline, calls, seq);
            return;
        }
        if (isToolFrameType(type)) {
            addToolSegment(timeline, frame.get("toolCallId"), seq);
        }
    }

    private static boolean isMessageBoundary(String type, String kind) {
        return (Objects.equals("message_start", type) || Objects.equals("message_end", type))
                && (Objects.equals("text", kind) || Objects.equals("reasoning", kind));
    }

    private static void markMessageBoundary(List<TranscriptSegment> timeline, String type, String kind, Long atMs) {
        if (CollectionUtils.isEmpty(timeline)) {
            return;
        }
        TranscriptSegment last = timeline.getLast();
        last.messageBoundary = true;
        if (Objects.equals("message_end", type) && Objects.equals(kind, last.kind)) {
            last.endedAt = atMs;
        }
    }

    private static void applyDeltaFrame(List<TranscriptSegment> timeline, Map<String, Object> frame, String kind,
                                        long seq, Long atMs) {
        if (!(frame.get("text") instanceof String text) || StringUtils.isEmpty(text)) {
            return;
        }
        String deltaKind = Objects.equals("reasoning", kind) ? "reasoning" : "text";
        TranscriptSegment last = CollectionUtils.isEmpty(timeline) ? null : timeline.getLast();
        if (last != null && Objects.equals(deltaKind, last.kind) && !last.messageBoundary) {
            last.text.append(text);
            last.lastFrameAt = atMs;
            return;
        }
        TranscriptSegment segment = new TranscriptSegment(deltaKind, text, null, seq, null);
        segment.startedAt = atMs;
        segment.lastFrameAt = atMs;
        timeline.add(segment);
    }

    private static void addSuspendedToolSegments(List<TranscriptSegment> timeline, List<?> calls, long seq) {
        for (Object raw : calls) {
            if (raw instanceof Map<?, ?> call) {
                addToolSegment(timeline, call.get("toolCallId"), seq);
            }
        }
    }

    private static boolean isToolFrameType(String type) {
        return switch (type) {
            case "tool_start", "tool_result", "confirm_request", "confirm_decision",
                 "frontend_tool_request", "frontend_tool_result" -> true;
            default -> false;
        };
    }

    private static void addToolSegment(List<TranscriptSegment> timeline, Object rawToolCallId, long seq) {
        if (!(rawToolCallId instanceof String toolCallId) || StringUtils.isBlank(toolCallId)
                || toolSegment(timeline, toolCallId) >= 0) {
            return;
        }
        timeline.add(new TranscriptSegment("tool", null, toolCallId, seq, null));
    }

    static int toolSegment(List<TranscriptSegment> timeline, String toolCallId) {
        if (StringUtils.isBlank(toolCallId)) {
            return -1;
        }
        for (int i = 0; i < CollectionUtils.size(timeline); i++) {
            TranscriptSegment segment = timeline.get(i);
            if (Objects.equals("tool", segment.kind) && Objects.equals(toolCallId, segment.toolCallId)) {
                return i;
            }
        }
        return -1;
    }

    private static MapRead mapOf(Object value) {
        if (!(value instanceof Map<?, ?> map) || MapUtils.isEmpty(map)) {
            return MapRead.absent();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() instanceof String key) {
                out.put(key, entry.getValue());
            }
        }
        return MapUtils.isEmpty(out) ? MapRead.absent() : new MapRead(true, out);
    }

    private record MapRead(boolean isPresent, Map<String, Object> map) {
        private static MapRead absent() {
            return new MapRead(false, Map.of());
        }
    }

    private static String stringOf(Object value) {
        return value instanceof String text ? text : null;
    }

    private static String defaultIfNull(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static Long longOf(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            return NumberUtils.createLong(text);
        }
        return null;
    }

    private static long longOf(Object value, long fallback) {
        Long parsed = longOf(value);
        return parsed == null ? fallback : parsed;
    }

    private static Long longOf(Object value, Long fallback) {
        Long parsed = longOf(value);
        return parsed == null ? fallback : parsed;
    }

}
