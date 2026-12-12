package com.example.configmgr.ai.resultview;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.util.Arrays;
import java.util.Optional;

/**
 * 视图种类（设计稿 §3.3）：<b>封闭枚举</b>，同时是前端渲染器注册表的查表键。
 *
 * <p>当前只有 {@code table} 与 {@code text}；{@code text} 仅由 {@code degraded}（{@code status=error}）
 * 产出，正常文本卡不再存在。
 */
public enum ResultViewKind {

    TABLE("table"),

    TEXT("text");

    private final String wire;

    ResultViewKind(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return this.wire;
    }

    /**
     * 未知值返回空 —— 调用方降级为 {@code fallback}，<b>不抛错</b>（§4-规则 1）。
     */
    public static Optional<ResultViewKind> fromWire(String wire) {
        if (StringUtils.isEmpty(wire)) {
            return Optional.empty();
        }
        return Arrays.stream(values()).filter(kind -> Strings.CS.equals(kind.wire, wire)).findFirst();
    }
}
