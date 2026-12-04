package com.example.configmgr.common.jackson;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateDeserializer;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateSerializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalTimeSerializer;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.lang.NonNull;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * ObjectMapper 配置工具类。
 *
 * <p>提供静态方法配置 ObjectMapper 的通用特性、时间模块、数字模块和字符串模块。
 * 不注册为 Spring Bean，由调用方自行决定如何使用（如注册 Jackson2ObjectMapperBuilderCustomizer
 * 或直接配置 ObjectMapper）。
 *
 * @since 2026-12-04
 */
public final class ObjectMapperCustomizers {

    private static final String DATE_TIME_FORMAT_PATTERN = "yyyy-MM-dd HH:mm:ss";

    private static final String DATE_FORMAT_PATTERN = "yyyy-MM-dd";

    private static final String TIME_FORMAT_PATTERN = "HH:mm:ss";

    private ObjectMapperCustomizers() {
    }

    /**
     * 创建对象映射构建器。
     *
     * <p>配置非空序列化、忽略未知属性、BigDecimal 明文输出、日期不输出为时间戳等，
     * 并注册时间模块、数字模块和字符串模块。
     *
     * @return 对象映射构建器
     */
    @NonNull
    public static Jackson2ObjectMapperBuilder createCustomizer() {
        return new Jackson2ObjectMapperBuilder().serializationInclusion(JsonInclude.Include.NON_NULL)
            .failOnUnknownProperties(false)
            .simpleDateFormat(DATE_TIME_FORMAT_PATTERN)
            .featuresToEnable(DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT)
            .featuresToEnable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .featuresToEnable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .featuresToEnable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .featuresToDisable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .featuresToDisable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .modules(createTimeModule(), createNumberModule(), createStringModule());
    }

    /**
     * 创建时间模块，配置 LocalDateTime/LocalDate/LocalTime 的序列化与反序列化格式。
     *
     * @return 时间模块
     */
    @NonNull
    public static Module createTimeModule() {
        return new JavaTimeModule().addSerializer(LocalDateTime.class,
                new LocalDateTimeSerializer(DateTimeFormatter.ofPattern(DATE_TIME_FORMAT_PATTERN, Locale.ROOT)))
            .addSerializer(LocalDate.class,
                new LocalDateSerializer(DateTimeFormatter.ofPattern(DATE_FORMAT_PATTERN, Locale.ROOT)))
            .addSerializer(LocalTime.class,
                new LocalTimeSerializer(DateTimeFormatter.ofPattern(TIME_FORMAT_PATTERN, Locale.ROOT)))
            .addDeserializer(LocalDateTime.class,
                new LocalDateTimeDeserializer(DateTimeFormatter.ofPattern(DATE_TIME_FORMAT_PATTERN, Locale.ROOT)))
            .addDeserializer(LocalDate.class,
                new LocalDateDeserializer(DateTimeFormatter.ofPattern(DATE_FORMAT_PATTERN, Locale.ROOT)))
            .addDeserializer(LocalTime.class,
                new LocalTimeDeserializer(DateTimeFormatter.ofPattern(TIME_FORMAT_PATTERN, Locale.ROOT)));
    }

    /**
     * 创建数字模块，配置 Long/BigInteger 序列化为字符串、BigDecimal 去尾随零。
     *
     * <p>Long/BigInteger 输出为十进制字符串，避免 JavaScript Number 静默取整。
     * Long/BigInteger 作为 Map 键时也输出为字符串。
     *
     * @return 数字模块
     */
    @NonNull
    public static Module createNumberModule() {
        return new SimpleModule().addSerializer(Long.TYPE, ToStringSerializer.instance)
            .addSerializer(Long.class, ToStringSerializer.instance)
            .addSerializer(BigInteger.class, ToStringSerializer.instance)
            .addSerializer(BigDecimal.class, BigDecimalStripTrailingZerosSerializer.INSTANCE)
            .addKeySerializer(Long.class, ToStringKeySerializer.INSTANCE)
            .addKeySerializer(BigInteger.class, ToStringKeySerializer.INSTANCE)
            .addDeserializer(BigDecimal.class, BigDecimalStripTrailingZerosDeserializer.INSTANCE);
    }

    /**
     * 创建字符串模块，配置字符串反序列化时去除首尾空格。
     *
     * @return 字符串模块
     */
    @NonNull
    public static Module createStringModule() {
        return new SimpleModule().addDeserializer(String.class, StringStripToNullDeserializer.INSTANCE);
    }
}
