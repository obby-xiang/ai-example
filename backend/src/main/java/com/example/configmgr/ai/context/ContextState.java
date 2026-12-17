package com.example.configmgr.ai.context;

import com.example.configmgr.common.StrictNumberParser;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话级上下文真值（设计稿 §3.4(b)）。
 *
 * <p>
 * 落 Redis HASH {@code ai:ctx:<sessionId>}，TTL = {@code app.ai.session-ttl} 且每次写/读 touch
 * （与会话同滑动）。字段名与设计稿逐键对应：{@code used/completion/turnNo/model/est/atMs/level/
 * turns/lost/reason/circuit/fails}，另加三个分项锚点
 * {@code systemTokens/toolsTokens/inputTokens}（端点重建分项时不必重新装配 system/tools ——
 * 那两个类目来自装配点，历史里没有）。
 *
 * <p>
 * {@code circuit}/{@code fails}/{@code openUntilMs} 由 {@link CompactionFuse} 维护。
 *
 * @param usedTokens       展示用真值（{@code usage.promptTokens}；压缩后先置估算并 {@code est=true}）
 * @param completionTokens 上次成功请求的输出 token（{@code nextEst} 的一项）
 * @param turnNo           会话内已完成的轮数（压缩归档键名的一维）
 * @param est              {@code usedTokens} 是否来自估算（{@code ≈} 的唯一来源）
 * @param atMs             最后一次记账时刻（服务端钟）
 * @param model            记账时的模型名（端点按它解析分母）
 * @param level            最近一次压缩级别（{@code none}/{@code L1}/{@code L2}/{@code L3}）
 * @param compactedTurns   最近一次压缩折叠掉的 Turn 数（L1 恒 0：只清结果不丢轮）
 * @param lostTokens       最近一次压缩丢掉的 token（L1 恒 0）
 * @param reason           最近一次压缩/跳过原因
 * @param circuit          熔断态（{@code closed}/{@code open}/{@code half_open}）
 * @param fuseFails        连续失败计数
 * @param systemTokens     人设 + 工作区快照的估算（装配点写入）
 * @param toolsTokens      本轮披露 schema 的估算（装配点写入）
 * @param inputTokens      本轮输入的估算（装配点写入）
 * @param openUntilMs      熔断冷却截止时刻（0 = 未打开）
 * @param providerId       记账时的 provider id（与 {@code model} 成对，端点解析分母时按这一对精确取行；
 *                         {@code null} = 无 provider 身份，上限按未知处理）
 */
public record ContextState(@JsonProperty("usedTokens") int usedTokens,
                           @JsonProperty("completionTokens") int completionTokens, @JsonProperty("turnNo") int turnNo,
                           @JsonProperty("est") boolean est,
                           @JsonProperty("atMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long atMs,
                           @JsonProperty("model") String model, @JsonProperty("level") String level,
                           @JsonProperty("compactedTurns") int compactedTurns,
                           @JsonProperty("lostTokens") int lostTokens,
                           @JsonProperty("reason") String reason, @JsonProperty("circuit") String circuit,
                           @JsonProperty("fuseFails") int fuseFails, @JsonProperty("systemTokens") int systemTokens,
                           @JsonProperty("toolsTokens") int toolsTokens, @JsonProperty("inputTokens") int inputTokens,
                           @JsonProperty("openUntilMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long openUntilMs,
                           @JsonProperty("providerId") @JsonFormat(shape = JsonFormat.Shape.STRING) Long providerId,
                           @JsonProperty("version") @JsonFormat(shape = JsonFormat.Shape.STRING) long version) {

    /**
     * 空态（会话从未记账）。
     */
    public static final ContextState EMPTY = new ContextState(0, 0, 0, false, 0L, null, "none", 0, 0, null, "closed", 0,
            0, 0, 0, 0L, null, 0L);

    private static final Logger log = LoggerFactory.getLogger(ContextState.class);

    @JsonIgnore
    public boolean isMeasured() {
        return this.atMs > 0L;
    }

    /**
     * 已压缩过（滞回判据的输入）。
     */
    public boolean hasEverCompacted() {
        return ContextTrigger.Level.fromWire(this.level) != ContextTrigger.Level.NONE;
    }

    /**
     * 记一轮的计量真值（轮末记账）。
     */
    public ContextState withUsage(int used, int completion, int turnNo, boolean estimated, long atMs, String model,
                                  int system, int tools, int input) {
        return withUsage(used, completion, turnNo, estimated, atMs, model, this.providerId, system, tools, input);
    }

    /**
     * 记一轮的计量真值（<b>provider 与 model 成对写入</b>）。
     *
     * <p>身份必须与本轮实际调用一致：端点与触发都按 {@code (providerId, model)} 解析分母，
     * 只记 model 会让同名模型在多个 provider 下（窗口不同）解析到别家/默认行。
     */
    public ContextState withUsage(int used, int completion, int turnNo, boolean estimated, long atMs, String model,
                                  Long providerId, int system, int tools, int input) {
        return new ContextState(Math.max(0, used), Math.max(0, completion), Math.max(0, turnNo), estimated, atMs, model,
                this.level, this.compactedTurns, this.lostTokens, this.reason, this.circuit, this.fuseFails,
                Math.max(0, system), Math.max(0, tools), Math.max(0, input), this.openUntilMs,
                providerId == null || providerId <= 0L ? null : providerId, this.version);
    }

    /**
     * 记一次压缩（级别/折叠轮数/丢失量/原因）。
     */
    public ContextState withCompaction(ContextTrigger.Level level, int turns, int lost, String reason, long atMs) {
        return new ContextState(this.usedTokens, this.completionTokens, this.turnNo, this.est, atMs, this.model,
                level.wire(), Math.max(0, turns), Math.max(0, lost), reason, this.circuit, this.fuseFails,
                this.systemTokens, this.toolsTokens, this.inputTokens, this.openUntilMs, this.providerId, this.version);
    }

    /**
     * 记熔断态（{@code circuit} / 连续失败数 / 冷却截止时刻）。
     */
    public ContextState withFuse(String circuit, int fails, long openUntilMs) {
        return new ContextState(this.usedTokens, this.completionTokens, this.turnNo, this.est, this.atMs, this.model,
                this.level, this.compactedTurns, this.lostTokens, this.reason, circuit, Math.max(0, fails),
                this.systemTokens, this.toolsTokens, this.inputTokens, Math.max(0L, openUntilMs), this.providerId,
                this.version);
    }

    public ContextState withVersion(long newVersion) {
        return new ContextState(this.usedTokens, this.completionTokens, this.turnNo, this.est, this.atMs, this.model,
                this.level, this.compactedTurns, this.lostTokens, this.reason, this.circuit, this.fuseFails,
                this.systemTokens, this.toolsTokens, this.inputTokens, this.openUntilMs, this.providerId,
                Math.max(0L, newVersion));
    }

    /**
     * Redis HASH 字段（值一律字符串：HASH 里不做类型推断，读侧按需解析）。
     */
    public Map<String, String> toFields() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("used", String.valueOf(this.usedTokens));
        fields.put("completion", String.valueOf(this.completionTokens));
        fields.put("turnNo", String.valueOf(this.turnNo));
        fields.put("est", String.valueOf(this.est));
        fields.put("atMs", String.valueOf(this.atMs));
        if (this.model != null) {
            fields.put("model", this.model);
        }
        fields.put("level", ObjectUtils.getIfNull(this.level, "none"));
        fields.put("turns", String.valueOf(this.compactedTurns));
        fields.put("lost", String.valueOf(this.lostTokens));
        if (this.reason != null) {
            fields.put("reason", this.reason);
        }
        fields.put("circuit", ObjectUtils.getIfNull(this.circuit, "closed"));
        fields.put("fails", String.valueOf(this.fuseFails));
        fields.put("systemTokens", String.valueOf(this.systemTokens));
        fields.put("toolsTokens", String.valueOf(this.toolsTokens));
        fields.put("inputTokens", String.valueOf(this.inputTokens));
        fields.put("openUntil", String.valueOf(this.openUntilMs));
        if (this.providerId != null && this.providerId > 0L) {
            fields.put("providerId", String.valueOf(this.providerId));
        }
        return fields;
    }

    /**
     * 读侧的宽松解析（缺字段/脏值一律按缺省；计量面不因一份脏 HASH 抛错）。
     */
    public static ContextState fromFields(Map<String, String> raw) {
        if (MapUtils.isEmpty(raw)) {
            return EMPTY;
        }
        return new ContextState(intOf(raw, "used", 0), intOf(raw, "completion", 0), intOf(raw, "turnNo", 0),
                Strings.CI.equals("true", raw.getOrDefault("est", "false")), longOf(raw, "atMs", 0L), raw.get("model"),
                raw.getOrDefault("level", "none"), intOf(raw, "turns", 0), intOf(raw, "lost", 0), raw.get("reason"),
                raw.getOrDefault("circuit", "closed"), intOf(raw, "fails", 0), intOf(raw, "systemTokens", 0),
                intOf(raw, "toolsTokens", 0), intOf(raw, "inputTokens", 0), longOf(raw, "openUntil", 0L),
                longOrNull(raw, "providerId"), 0L).withVersion(longOf(raw, "version", 0L));
    }

    private static int intOf(Map<String, String> raw, String key, int fallback) {
        String value = StringUtils.trim(raw.get(key));
        if (StringUtils.isEmpty(value)) {
            return fallback;
        }
        try {
            return StrictNumberParser.parseInt(value);
        } catch (NumberFormatException ex) {
            log.warn("context state field is not a valid int key={} valueLength={}", key,
                    StringUtils.length(value), ex);
            return fallback;
        }
    }

    private static long longOf(Map<String, String> raw, String key, long fallback) {
        String value = StringUtils.trim(raw.get(key));
        if (StringUtils.isEmpty(value)) {
            return fallback;
        }
        try {
            return StrictNumberParser.parseLong(value);
        } catch (NumberFormatException ex) {
            log.warn("context state field is not a valid long key={} valueLength={}", key,
                    StringUtils.length(value), ex);
            return fallback;
        }
    }

    /**
     * 可空的长整型字段（缺字段/脏值 ⇒ {@code null}，不把 0 冒充成 provider id）。
     */
    private static Long longOrNull(Map<String, String> raw, String key) {
        String value = raw.get(key);
        if (StringUtils.isBlank(value)) {
            return null;
        }
        long parsed;
        try {
            parsed = StrictNumberParser.parseLong(StringUtils.trim(value));
        } catch (NumberFormatException ex) {
            log.warn("context state field is not a valid nullable long key={} valueLength={}", key,
                    StringUtils.length(value), ex);
            return null;
        }
        return parsed > 0L ? parsed : null;
    }

}
