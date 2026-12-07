package com.example.configmgr.ai.config;

/**
 * AI 可用性判定（读 {@link AiConfigService#availability()} 的内存快照）。
 *
 * <p>四档机器码：{@code AI_UNAVAILABLE}（无 provider，或硬绑定的 provider 已停用/不存在）/
 * {@code AI_KEY_MISSING}（key 缺失）/ {@code AI_KEY_UNREADABLE}（DB 托管 key 解不开）/
 * {@code NO_MODEL_CONFIGURED}（provider 与 key 都在，但没有该 provider 自己的可用模型）。
 *
 * <p>硬绑定（{@code default.providerId} 存在）时不看其他 provider：绑定行不可用即整条 AI 不可用，
 * 不静默换家。未设置默认目标时按库序取第一个能给出自己默认模型的 provider —— 仍然只在该 provider
 * 自己的 allowlist 里取模型，不按名字跨 provider 猜。
 *
 * <p>无 key / key 解不开的文案都指向「设置 → AI」，错误码为 {@code AI_UNAVAILABLE}。
 */
public class AiAvailability {

    private final AiConfigService configService;

    public AiAvailability(AiConfigService configService) {
        this.configService = configService;
    }

    public boolean isAvailable() {
        return this.configService.availability().available();
    }

    /**
     * 503 响应体的 code 字段（前端据此展示"AI 未启用"）；可用时为 {@code AI_AVAILABLE}。
     */
    public String code() {
        return this.configService.availability().code();
    }

    public String reason() {
        return this.configService.availability().reason();
    }

}
