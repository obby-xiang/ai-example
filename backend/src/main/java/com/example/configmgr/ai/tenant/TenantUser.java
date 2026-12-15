package com.example.configmgr.ai.tenant;

/**
 * 一次 AI 对话的身份（租户 + 用户），不可变。
 *
 * <p>
 * 租户与用户 id 为 primitive long，任意 long 值均有效（0、负数与其他长整型值同样有效）；
 * 有效性只约束身份对象/上下文存在，不再按数值范围追加无效判断。
 *
 * <p>
 * {@code userId = -1} 仍保留为系统任务约定账号标识，但身份有效性不以符号或特殊值限制。
 */
public record TenantUser(long tenantId, long userId) {

    /**
     * 系统账号的用户 id（系统任务约定标识）。
     */
    public static final long SYSTEM_USER_ID = -1L;

}
