package com.example.configmgr.common.jackson;

import org.apache.commons.lang3.StringUtils;

/**
 * 统一 JSON 数字读取的边界工具。
 *
 * <p>
 * JSON 线上形态是十进制字符串（{@code AiJsonUtils.OBJECT_MAPPER} 把 long 序列化为字符串）；
 * 进程内尚未序列化的帧/元数据仍是 {@code long}，因此只额外接受精确的 {@link Long} 投影。
 * 其他数值类型（{@code Integer}/{@code Double}/{@code BigDecimal} 等）与非十进制字符串一律视为
 * 契约漂移并明确失败，不再静默折算成 {@code null}。
 */
public final class JsonValues {

    private JsonValues() {
    }

    /**
     * 读取 JSON 往返后的 Long；{@code null} 只表示字段缺失。
     *
     * @throws IllegalArgumentException 值既不是十进制字符串，也不是进程内 {@link Long} 投影
     */
    public static Long longValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Long number) {
            return number;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("JSON long must be a decimal string, got " + value.getClass().getName());
        }
        if (StringUtils.isBlank(text)) {
            throw new IllegalArgumentException("JSON long must not be blank");
        }
        try {
            return Long.parseLong(text);
        }
        catch (NumberFormatException ex) {
            throw new IllegalArgumentException("JSON long is not a decimal long: " + text, ex);
        }
    }
}
