package com.example.configmgr.ai.tool;

import org.apache.commons.lang3.Strings;

/**
 * 工具结果技术占位符的常量与展示判定。
 */
public final class ToolResultPlaceholders {

    /**
     * 占位符正文（模型面/用户面同一份中性文案；不含工具名、token 估算或 toolCallId）。
     */
    public static final String PLACEHOLDER_TEXT = "[较早的工具结果已清理]";

    /**
     * 占位符前缀（幂等判据）。
     */
    public static final String PLACEHOLDER_PREFIX = PLACEHOLDER_TEXT;

    private ToolResultPlaceholders() {
    }

    /**
     * 是否已是技术占位符。
     */
    public static boolean isAlreadyCleared(String data) {
        return data != null && Strings.CS.startsWith(data, PLACEHOLDER_PREFIX);
    }
}
