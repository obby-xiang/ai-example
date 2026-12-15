package com.example.configmgr.ai.config.db;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.UpdateTimestamp;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 按租户隔离的配置键值（{@code ai_setting}，单租户内一行 = 一个键）。
 *
 * <p>
 * 当前键：{@code default.providerId} / {@code default.modelId} / {@code default.temperature} /
 * {@code default.topP} / {@code default.maxTokens} / {@code allow.userParams} / {@code config.version}。
 * 主键为 {@code (tenant_id, setting_key)}，不存在无租户的全局键。
 */
@Getter
@Setter
@ToString(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "ai_setting")
@IdClass(AiSetting.Key.class)
public class AiSetting {

    /**
     * 快照版本号键（租户内唯一权威来源）。
     */
    public static final String CONFIG_VERSION = "config.version";

    public static final String DEFAULT_MODEL_ID = "default.modelId";

    /**
     * 默认目标的 provider 绑定（{@code default.providerId}）。
     */
    public static final String DEFAULT_PROVIDER_ID = "default.providerId";

    public static final String DEFAULT_TEMPERATURE = "default.temperature";

    public static final String DEFAULT_TOP_P = "default.topP";

    public static final String DEFAULT_MAX_TOKENS = "default.maxTokens";

    public static final String ALLOW_USER_PARAMS = "allow.userParams";

    /**
     * 复合主键。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {

        private Long tenantId;

        private String settingKey;

        public Key(Long tenantId, String settingKey) {
            this.tenantId = tenantId;
            this.settingKey = settingKey;
        }
    }

    @JsonIgnore
    @ToString.Include
    @Id
    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @ToString.Include
    @Id
    @Column(name = "setting_key", length = 64)
    @JsonProperty("settingKey")
    private String settingKey;

    @Column(name = "value_json", length = 2048)
    @JsonProperty("valueJson")
    private String valueJson;

    @ToString.Include
    @UpdateTimestamp
    @Column(name = "updated_at")
    @JsonProperty("updatedAt")
    private LocalDateTime updatedAt;
}
