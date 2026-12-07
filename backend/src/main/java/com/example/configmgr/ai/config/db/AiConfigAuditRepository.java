package com.example.configmgr.ai.config.db;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 配置变更审计仓储（{@code ai_config_audit}；设计稿 §3.1 的 P2 表）。
 *
 * <p>
 * 写路径每一次变更都落一行（key 面只写 {@code last4} + 动作，见
 * {@link AiConfigAudit#getDiffJson()}）；本接口不提供自定义的无界读取。
 */
public interface AiConfigAuditRepository extends JpaRepository<AiConfigAudit, Long> {
}
