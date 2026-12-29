package com.example.configmgr.ai.config;

/**
 * AI 发布缓存版本命名空间。
 *
 * <p>需要发版刷新模型清单和知识库缓存时递增版本；不要加入对话数据。
 * 新版本实例从新 Key 重建缓存，旧 Key 按既有 TTL 自然过期。
 */
public final class AiReleaseCacheVersion {

    public static final String CURRENT = "v1";

    private AiReleaseCacheVersion() {
    }
}
