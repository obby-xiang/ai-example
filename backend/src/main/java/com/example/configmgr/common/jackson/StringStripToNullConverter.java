package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.util.StdConverter;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.apache.commons.lang3.StringUtils;

/**
 * 字符串去除首尾空格转换器
 *
 * @since 2026-03-21
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class StringStripToNullConverter extends StdConverter<Object, String> {

    /**
     * 字符串去除首尾空格转换器实例
     */
    public static final StringStripToNullConverter INSTANCE = new StringStripToNullConverter();

    @Override
    public String convert(Object value) {
        return value instanceof String stringValue ? StringUtils.stripToNull(stringValue) : null;
    }
}
