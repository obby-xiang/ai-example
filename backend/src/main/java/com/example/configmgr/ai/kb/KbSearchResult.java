package com.example.configmgr.ai.kb;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.List;

/**
 * {@code kb_search} 的结果（正常命中/无命中与不可用状态）。
 *
 * <p>状态语义（定稿契约，测试按字面量锁定）：
 * <ul>
 * <li>{@link State#OK}：≥3 条命中；</li>
 * <li>{@link State#LOW_CONFIDENCE}：1–2 条命中，且所有条目标 {@code match=low}
 * （"只有一两条"本身就是低置信的强信号，不能让模型当成确定答案）；</li>
 * <li>{@link State#NO_MATCH}：0 条 + 分析后的检索词 + 2–3 个近似标题（<b>仅标题文本</b>，
 * 不带 doc_id、不是命中；只用于换词重查，不是静默空数组）；</li>
 * <li>{@link State#ERROR}：检索异常，原始原因仅供服务端日志，由工具层转为真实失败；</li>
 * <li>{@link State#NOT_READY}：索引尚未建好，由工具层转为真实不可用结局；</li>
 * <li>{@link State#DISABLED}：知识库未启用，由工具层转为真实不可用结局；</li>
 * <li>{@link State#INVALID_QUERY}：查询为空/全为停用字符（参数问题，由工具层转成参数异常）。</li>
 * </ul>
 */
public record KbSearchResult(@JsonProperty("state") State state, @JsonProperty("hits") List<KbSearchHit> hits,
                             @JsonProperty("searchedTerms") List<String> searchedTerms,
                             @JsonProperty("suggestions") List<String> suggestions,
                             @JsonProperty("error") String error) {

    public enum State {
        OK, LOW_CONFIDENCE, NO_MATCH, ERROR, NOT_READY, DISABLED, INVALID_QUERY
    }

    public KbSearchResult {
        hits = List.copyOf(ObjectUtils.getIfNull(hits, List.of()));
        searchedTerms = List.copyOf(ObjectUtils.getIfNull(searchedTerms, List.of()));
        suggestions = List.copyOf(ObjectUtils.getIfNull(suggestions, List.of()));
        error = StringUtils.defaultString(error);
    }

    public static KbSearchResult ok(List<KbSearchHit> hits, List<String> terms) {
        return new KbSearchResult(State.OK, hits, terms, List.of(), "");
    }

    public static KbSearchResult lowConfidence(List<KbSearchHit> hits, List<String> terms) {
        return new KbSearchResult(State.LOW_CONFIDENCE, hits, terms, List.of(), "");
    }

    public static KbSearchResult noMatch(List<String> terms, List<String> suggestions) {
        return new KbSearchResult(State.NO_MATCH, List.of(), terms, suggestions, "");
    }

    public static KbSearchResult error(String message) {
        return new KbSearchResult(State.ERROR, List.of(), List.of(), List.of(), message);
    }

    public static KbSearchResult notReady() {
        return new KbSearchResult(State.NOT_READY, List.of(), List.of(), List.of(), "");
    }

    public static KbSearchResult disabled() {
        return new KbSearchResult(State.DISABLED, List.of(), List.of(), List.of(), "");
    }

    public static KbSearchResult invalid(String message) {
        return new KbSearchResult(State.INVALID_QUERY, List.of(), List.of(), List.of(), message);
    }
}
