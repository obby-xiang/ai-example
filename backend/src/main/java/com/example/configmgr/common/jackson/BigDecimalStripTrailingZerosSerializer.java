package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.ser.std.NumberSerializer;
import com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer;
import com.fasterxml.jackson.databind.type.TypeFactory;

import java.math.BigDecimal;

/**
 * 数字去除尾随零序列化器
 *
 * @since 2026-03-21
 */
public class BigDecimalStripTrailingZerosSerializer extends StdDelegatingSerializer {

    /**
     * 数字去除尾随零序列化器实例
     */
    public static final BigDecimalStripTrailingZerosSerializer INSTANCE = new BigDecimalStripTrailingZerosSerializer();

    private BigDecimalStripTrailingZerosSerializer() {
        super(BigDecimalStripTrailingZerosConverter.INSTANCE,
            TypeFactory.defaultInstance().constructType(BigDecimal.class),
            NumberSerializer.bigDecimalAsStringSerializer());
    }
}
