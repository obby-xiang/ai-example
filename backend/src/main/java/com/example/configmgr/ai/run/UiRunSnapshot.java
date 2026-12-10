package com.example.configmgr.ai.run;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * 一轮对话的<b>唯一 UI 恢复快照</b>（{@code ai:uisnap:{runTag}} 的值对象）。
 *
 * <p>快照整体替换，不做字段级合并：浏览器刷新/多端恢复都只能以它为准，再按
 * {@link #coveredSeq()} 续传增量。它由 {@link UiRunProjector} 从同一份帧流投影产生 ——
 * SSE 实时帧、快照与后续 outbox 消费的是同一个投影，不存在第二份 UI 状态。
 *
 * <p><b>身份自描述</b>：{@code runId} 不是跨租户唯一性证明，快照因此同时携带记录身份
 * （{@code tenantId}/{@code userId}），供后续 API/日志按记录归属而不是按请求上下文解释数据。
 *
 * <p><b>序号口径</b>：{@code coveredSeq} 是<b>包含式</b>末帧序号，只覆盖真正落档的业务帧；
 * {@code snapshotVersion} 每记录一帧（或一次 pending 投影）单调 +1，供 CAS/fence 对账。
 *
 * <p><b>JSON 口径</b>：所有 {@code long}/{@code Long} 字段一律十进制字符串
 * （前端按字符串比较序号，避免 JS 数字精度丢失）。
 *
 * @param runId            本轮标识
 * @param sessionId        会话标识
 * @param tenantId         记录归属租户
 * @param userId           记录归属用户
 * @param runEpoch         快照所属租约 epoch（0 = 无租约写入）
 * @param snapshotVersion  快照版本（单调递增）
 * @param coveredSeq       已完整覆盖的包含式末帧序号（0 = 尚无业务帧）
 * @param status           轮次状态（RUNNING / SUSPENDED / DONE / FAILED / CANCELLED）
 * @param parts            有序 text/reasoning/tool 段
 * @param pending          待决条目（按到达顺序，字段自包含）
 * @param terminal         终态事实（{@code null} = 未终态）
 * @param materializedAtMs 本快照物化时刻（服务端钟）
 */
public record UiRunSnapshot(@JsonProperty("runId") String runId,
                            @JsonProperty("sessionId") String sessionId,
                            @JsonProperty("tenantId") @JsonFormat(shape = JsonFormat.Shape.STRING) long tenantId,
                            @JsonProperty("userId") @JsonFormat(shape = JsonFormat.Shape.STRING) long userId,
                            @JsonProperty("runEpoch") @JsonFormat(shape = JsonFormat.Shape.STRING) long runEpoch,
                            @JsonProperty("snapshotVersion") @JsonFormat(shape = JsonFormat.Shape.STRING) long snapshotVersion,
                            @JsonProperty("coveredSeq") @JsonFormat(shape = JsonFormat.Shape.STRING) long coveredSeq,
                            @JsonProperty("status") String status,
                            @JsonProperty("parts") List<Part> parts,
                            @JsonProperty("pending") List<Pending> pending,
                            @JsonProperty("terminal") Terminal terminal,
                            @JsonProperty("materializedAtMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long materializedAtMs) {

    /**
     * 反序列化缺字段时把列表归一为空列表（"没有段"与"字段缺失"都不得变成 null）。
     */
    public UiRunSnapshot {
        parts = parts == null ? List.of() : List.copyOf(parts);
        pending = pending == null ? List.of() : List.copyOf(pending);
    }

    /**
     * 一个有序展示段：正文、思考或工具。
     *
     * @param kind            段类型（{@code text} / {@code reasoning} / {@code tool}）
     * @param text            正文/思考文本；工具段为 null
     * @param toolCallId      工具段对应的调用 id；正文/思考段为 null
     * @param seq             该段首帧的业务序号
     * @param startedAt       段开始帧时刻（epoch 毫秒）
     * @param endedAt         段结束帧时刻（epoch 毫秒）
     * @param lastFrameAt     段内最后一帧时刻（epoch 毫秒）
     * @param messageBoundary 该段是否在消息边界上闭合
     * @param entryId         transcript 条目归属（未认领为 null）
     * @param tool            工具段的业务投影（非工具段为 null）
     */
    public record Part(@JsonProperty("kind") String kind,
                       @JsonProperty("text") String text,
                       @JsonProperty("toolCallId") String toolCallId,
                       @JsonProperty("seq") @JsonFormat(shape = JsonFormat.Shape.STRING) long seq,
                       @JsonProperty("startedAt") @JsonFormat(shape = JsonFormat.Shape.STRING) Long startedAt,
                       @JsonProperty("endedAt") @JsonFormat(shape = JsonFormat.Shape.STRING) Long endedAt,
                       @JsonProperty("lastFrameAt") @JsonFormat(shape = JsonFormat.Shape.STRING) Long lastFrameAt,
                       @JsonProperty("messageBoundary") boolean messageBoundary,
                       @JsonProperty("entryId") String entryId,
                       @JsonProperty("tool") Tool tool) {
    }

    /**
     * 工具段的业务投影：名称、参数、结果、预检与结局。
     *
     * @param name      工具名
     * @param kind      挂起种类（CONFIRM / FRONTEND / BACKEND）
     * @param args      模型给出的参数原文（JSON 字符串）
     * @param result    结果原文（人读通道；未执行为 null）
     * @param executed  是否已执行完成
     * @param preflight 只读预检/展示摘要（无预检为 null）
     * @param status    条目状态（PENDING / APPROVED / EXECUTED / ...）
     * @param outcome   结局（ok / failed / skipped / cancelled；未知为 null）
     * @param code      机器可读码（无码为 null）
     */
    public record Tool(@JsonProperty("name") String name,
                       @JsonProperty("kind") String kind,
                       @JsonProperty("args") String args,
                       @JsonProperty("result") String result,
                       @JsonProperty("executed") boolean executed,
                       @JsonProperty("preflight") Map<String, Object> preflight,
                       @JsonProperty("status") String status,
                       @JsonProperty("outcome") String outcome,
                       @JsonProperty("code") String code) {
    }

    /**
     * 一条待决条目的<b>自包含</b>投影：恢复卡不需要回查其它段即可渲染与执行对账。
     *
     * <p>{@code decision/decidedAt/submittedValues/status/outcome/code} 来自
     * {@code TranscriptEntries.toolCallState} 这一唯一历史投影；其余执行/请求事实来自条目本身。
     * {@code submittedValues} 保持权威原文（整段 JSON 对象文档），不是草稿，也不含浏览器本地输入。
     *
     * @param batchIndex      挂起批次内序号（= 到达顺序，自 0 起）
     * @param toolCallId      工具调用 id
     * @param name            工具名
     * @param kind            挂起种类
     * @param args            模型给出的参数原文
     * @param status          条目状态
     * @param req             请求帧是否已真正发出
     * @param decision        人的决策（approved / rejected / cancel；未决为 null）
     * @param decidedAt       决策时刻（epoch 毫秒；未决为 null）
     * @param submittedValues 权威提交值原文（仅成功的前端工具且结果是整段 JSON 对象文档）
     * @param outcome         结局（未决不写）
     * @param code            机器可读码（无码为 null）
     * @param result          结果原文
     * @param preflight       预检/展示摘要（无预检为 null）
     * @param executed        是否已执行完成
     * @param executedBy      执行者实例
     * @param claimedAtMs     认领时刻（0 = 未认领）
     * @param claimedEpoch    认领所用租约 epoch（0 = 无租约）
     * @param expiresAt       绝对到期时刻（null = 无期限）
     * @param irreversible    是否不可撤销
     */
    public record Pending(@JsonProperty("batchIndex") int batchIndex,
                          @JsonProperty("toolCallId") String toolCallId,
                          @JsonProperty("name") String name,
                          @JsonProperty("kind") String kind,
                          @JsonProperty("args") String args,
                          @JsonProperty("status") String status,
                          @JsonProperty("req") boolean req,
                          @JsonProperty("decision") String decision,
                          @JsonProperty("decidedAt") @JsonFormat(shape = JsonFormat.Shape.STRING) Long decidedAt,
                          @JsonProperty("submittedValues") String submittedValues,
                          @JsonProperty("outcome") String outcome,
                          @JsonProperty("code") String code,
                          @JsonProperty("result") String result,
                          @JsonProperty("preflight") Map<String, Object> preflight,
                          @JsonProperty("executed") boolean executed,
                          @JsonProperty("executedBy") String executedBy,
                          @JsonProperty("claimedAtMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long claimedAtMs,
                          @JsonProperty("claimedEpoch") @JsonFormat(shape = JsonFormat.Shape.STRING) long claimedEpoch,
                          @JsonProperty("expiresAt") @JsonFormat(shape = JsonFormat.Shape.STRING) Long expiresAt,
                          @JsonProperty("irreversible") boolean irreversible,
                          @JsonProperty("hitl") boolean hitl,
                          @JsonProperty("claimantId") String claimantId) {

        /*
         * 刻意不含 executionToken：令牌随请求帧下发、刷新后必须重新 reissue 才能拿到新令牌，
         * 快照只承载"谁认领了"（claimantId）与本轮执行事实。把令牌放进快照会被误当成长期凭证。
         */
    }

    /**
     * 终态事实：类型、取消位、错误码/文案与成功终帧的模型/用量。
     *
     * @param type      终帧类型（{@code done} / {@code error}）
     * @param cancelled 是否用户取消（仅 done）
     * @param code      错误码（仅 error；无码为 null）
     * @param message   用户文案（仅 error；无文案为 null）
     * @param model     本轮模型（仅 done；未知为 null）
     * @param usage     token 用量（仅 done；无计量为 null）
     */
    public record Terminal(@JsonProperty("type") String type,
                           @JsonProperty("cancelled") boolean cancelled,
                           @JsonProperty("code") String code,
                           @JsonProperty("message") String message,
                           @JsonProperty("model") String model,
                           @JsonProperty("usage") Map<String, Object> usage) {
    }

}
