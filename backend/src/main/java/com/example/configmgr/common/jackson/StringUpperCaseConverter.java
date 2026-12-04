package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.util.StdConverter;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.apache.commons.lang3.StringUtils;

/**
 * 字符串大写转换器
 *
 * @since 2026-05-13
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class StringUpperCaseConverter extends StdConverter<Object, String> {

    /**
     * 字符串大写转换器实例
     */
    public static final StringUpperCaseConverter INSTANCE = new StringUpperCaseConverter();

    @Override
    public String convert(Object value) {
        return value instanceof String stringValue ? StringUtils.toRootUpperCase(stringValue) : null;
    }
}
