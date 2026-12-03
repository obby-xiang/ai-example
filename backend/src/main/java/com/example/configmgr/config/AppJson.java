package com.example.configmgr.config;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.TimeZone;

/**
 * 项目唯一的 JSON 入口。
 *
 * <p>这里的 {@link #MAPPER} 是 Spring MVC 自动响应、SSE、Redis/内部 JSON 共用的同一实例。
 * 静态初始化完成后不再修改；Jackson 的 {@code ObjectMapper} 在配置完成后是线程安全的。
 *
 * <p>Long/long 的全局规则：一律输出十进制字符串，避免 JavaScript Number 静默取整。
 * 显式 {@code @JsonFormat(shape=STRING)} 仍走字符串；字符串到 Long/long 的反序列化保持
 * Jackson 默认（"123" 可读成 123）。
 *
 * <p>历史 canonical 指纹曾用 JSON number 表示 Long。为兼容旧 pending/幂等数据，
 * {@link #legacyCanonicalWriter()} 提供确定性的旧格式（Long 输出 number）写入器；
 * 它与 {@link #MAPPER} 共用同一实例，只是通过写属性切换序列化分支，不创建的第二个 mapper。
 */
public final class AppJson {

    /**
     * 全项目唯一的 ObjectMapper 实例。
     */
    public static final ObjectMapper MAPPER = createMapper();

    /**
     * 旧 canonical 格式的写属性键（仅内部使用）。
     */
    private static final Object LEGACY_CANONICAL = new Object();

    private AppJson() {
    }

    /**
     * 读取 JSON 往返后的 Long：兼容新格式（十进制字符串）与旧格式（number）。
     *
     * @return 无法解析时返回 {@code null}
     */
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

    /**
     * 旧 canonical 指纹格式：Long/long 仍写成 JSON number（与改造前一致），并按键排序。
     *
     * <p>只用于指纹/幂等兼容，不用于任何对外响应。
     */
    public static ObjectWriter legacyCanonicalWriter() {
        return MAPPER.writer()
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .withAttribute(LEGACY_CANONICAL, Boolean.TRUE);
    }

    private static ObjectMapper createMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.setDateFormat(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss"));
        mapper.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));

        SimpleModule longAsString = new SimpleModule("long-as-string");
        LongAsStringSerializer serializer = new LongAsStringSerializer();
        longAsString.addSerializer(Long.class, serializer);
        longAsString.addSerializer(Long.TYPE, serializer);
        mapper.registerModule(longAsString);
        return mapper;
    }

    /**
     * 所有 Long/long 输出十进制字符串；显式 {@code @JsonFormat(shape=STRING)} 仍优先。
     * 旧 canonical 写入器通过属性切回 number，保证既有指纹可重算。
     */
    private static final class LongAsStringSerializer extends JsonSerializer<Long> implements ContextualSerializer {

        @Override
        public void serialize(Long value, JsonGenerator generator, SerializerProvider serializers)
                throws IOException {
            if (Boolean.TRUE.equals(serializers.getAttribute(LEGACY_CANONICAL))) {
                generator.writeNumber(value);
            } else {
                generator.writeString(value.toString());
            }
        }

        @Override
        public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property) {
            if (property != null) {
                JsonFormat format = property.getAnnotation(JsonFormat.class);
                if (format != null && format.shape() == JsonFormat.Shape.STRING) {
                    return ToStringSerializer.instance;
                }
            }
            return this;
        }
    }
}
