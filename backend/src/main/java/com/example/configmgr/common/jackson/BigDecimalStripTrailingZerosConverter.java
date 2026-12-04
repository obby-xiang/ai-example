package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.util.StdConverter;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * 数字去除尾随零转换器
 *
 * @since 2026-03-21
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class BigDecimalStripTrailingZerosConverter extends StdConverter<Object, BigDecimal> {

    /**
     * 数字去除尾随零转换器实例
     */
    public static final BigDecimalStripTrailingZerosConverter INSTANCE = new BigDecimalStripTrailingZerosConverter();

    @Override
    public BigDecimal convert(Object value) {
        return value instanceof BigDecimal bigDecimalValue ? bigDecimalValue.stripTrailingZeros() : null;
    }
}
