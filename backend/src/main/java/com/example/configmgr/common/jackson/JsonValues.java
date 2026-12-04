package com.example.configmgr.common.jackson;

/**
 * 统一 JSON 数字读取的边界工具（迁自旧 JSON 入口）。
 */
public final class JsonValues {

    private JsonValues() {
    }

    /** 读取 JSON 往返后的 Long：兼容新格式（十进制字符串）与旧格式（number）。 */
    public static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
