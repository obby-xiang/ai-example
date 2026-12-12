package com.example.configmgr.common;

import org.apache.commons.lang3.StringUtils;

/**
 * Unicode 空白判定，包含 {@link Character#isWhitespace(int)} 不覆盖的全角空格等空白字符。
 */
public final class BlankText {

    private BlankText() {
    }

    public static boolean isBlank(String value) {
        if (StringUtils.isEmpty(value)) {
            return true;
        }
        int length = StringUtils.length(value);
        for (int offset = 0; offset < length; ) {
            int codePoint = value.codePointAt(offset);
            if (!isWhitespace(codePoint)) {
                return false;
            }
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    public static boolean hasBoundaryWhitespace(String value) {
        if (StringUtils.isEmpty(value)) {
            return false;
        }
        int length = StringUtils.length(value);
        return isWhitespace(value.codePointAt(0)) || isWhitespace(value.codePointBefore(length));
    }

    private static boolean isWhitespace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }

}
