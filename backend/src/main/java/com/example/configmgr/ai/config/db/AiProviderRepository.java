package com.example.configmgr.ai.config.db;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 租户内的 provider 主档仓储。
 */
public interface AiProviderRepository extends JpaRepository<AiProvider, Long> {

    Optional<AiProvider> findByTenantIdAndCode(Long tenantId, String code);

    Optional<AiProvider> findByIdAndTenantId(Long id, Long tenantId);

    List<AiProvider> findAllByTenantIdOrderBySortOrderAscIdAsc(Long tenantId);

    long countByTenantId(Long tenantId);
}
