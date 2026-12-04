package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;
import com.fasterxml.jackson.databind.deser.std.StdDelegatingDeserializer;
import com.fasterxml.jackson.databind.type.TypeFactory;

import java.math.BigDecimal;

/**
 * 数字去除尾随零反序列化器
 *
 * @since 2026-03-21
 */
public class BigDecimalStripTrailingZerosDeserializer extends StdDelegatingDeserializer<BigDecimal> {

    /**
     * 数字去除尾随零反序列化器实例
     */
    public static final BigDecimalStripTrailingZerosDeserializer INSTANCE
        = new BigDecimalStripTrailingZerosDeserializer();

    private BigDecimalStripTrailingZerosDeserializer() {
        super(BigDecimalStripTrailingZerosConverter.INSTANCE,
            TypeFactory.defaultInstance().constructType(BigDecimal.class),
            NumberDeserializers.BigDecimalDeserializer.instance);
    }
}
