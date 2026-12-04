package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;

import java.io.IOException;

/**
 * 转字符串键序列化器
 *
 * @since 2026-03-21
 */
public class ToStringKeySerializer extends StdSerializer<Object> {

    /**
     * 转字符串键序列化器实例
     */
    public static final ToStringKeySerializer INSTANCE = new ToStringKeySerializer();

    private ToStringKeySerializer() {
        super(Object.class);
    }

    @Override
    public void serialize(Object value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        gen.writeFieldName(value.toString());
    }
}
