package com.example.configmgr.ai.config;

import com.example.configmgr.common.jackson.ObjectMapperCustomizers;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * AI 域统一的 JSON 入口。
 *
 * <p>统一注册数字模块（Long/BigInteger 序列化为十进制字符串）和字符串模块
 * （反序列化时去首尾空格），保证 AI 对话数据在 Redis 存取与 SSE 输出中的 JSON 行为一致。
 *
 * @since 2026-12-04
 */
public final class AiJsonUtils {

    /**
     * AI 域唯一的 ObjectMapper 实例。
     */
    public static final ObjectMapper OBJECT_MAPPER = createMapper();

    private AiJsonUtils() {
    }

    private static ObjectMapper createMapper() {
        ObjectMapper mapper = new ObjectMapper();
        ObjectMapperCustomizers.createCustomizer().configure(mapper);
        return mapper;
    }
}
