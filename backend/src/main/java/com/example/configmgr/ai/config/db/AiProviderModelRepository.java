package com.example.configmgr.ai.config.db;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 租户内的模型 allowlist 仓储（唯一键 {@code (tenant_id, provider_id, model_id)}）。
 */
public interface AiProviderModelRepository extends JpaRepository<AiProviderModel, Long> {

    List<AiProviderModel> findByTenantIdAndProviderIdInOrderBySortOrderAscIdAsc(Long tenantId,
                                                                                Collection<Long> providerIds);

    Optional<AiProviderModel> findByTenantIdAndProviderIdAndModelId(Long tenantId, Long providerId, String modelId);

    List<AiProviderModel> findByTenantIdAndProviderId(Long tenantId, Long providerId);
}
