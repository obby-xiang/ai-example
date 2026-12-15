package com.example.configmgr.ai.config.db;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 租户配置键值仓储（主键 = tenant_id + setting_key）。
 */
public interface AiSettingRepository extends JpaRepository<AiSetting, AiSetting.Key> {

    Optional<AiSetting> findByTenantIdAndSettingKey(Long tenantId, String settingKey);

    List<AiSetting> findAllByTenantId(Long tenantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select setting from AiSetting setting where setting.tenantId = :tenantId and setting.settingKey = :settingKey")
    Optional<AiSetting> findByTenantIdAndSettingKeyForUpdate(@Param("tenantId") Long tenantId,
                                                             @Param("settingKey") String settingKey);
}
