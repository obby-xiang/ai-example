package com.example.configmgr.ai.tenant;

/**
 * 一次 AI 对话的身份（租户 + 用户），不可变。
 *
 * <p>
 * 租户与用户 id 为 primitive long，任意 long 值均有效（0、负数与其他长整型值同样有效）；
 * 有效性只约束身份对象/上下文存在，不再按数值范围追加无效判断。
 */
public record TenantUser(long tenantId, long userId) {

}
