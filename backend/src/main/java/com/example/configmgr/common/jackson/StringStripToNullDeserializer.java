package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.databind.deser.std.StdDelegatingDeserializer;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;
import com.fasterxml.jackson.databind.type.TypeFactory;

/**
 * 字符串去除首尾空格反序列化器
 *
 * @since 2026-03-21
 */
public class StringStripToNullDeserializer extends StdDelegatingDeserializer<String> {

    /**
     * 字符串去除首尾空格反序列化器实例
     */
    public static final StringStripToNullDeserializer INSTANCE = new StringStripToNullDeserializer();

    private StringStripToNullDeserializer() {
        super(StringStripToNullConverter.INSTANCE, TypeFactory.defaultInstance().constructType(String.class),
            StringDeserializer.instance);
    }
}
