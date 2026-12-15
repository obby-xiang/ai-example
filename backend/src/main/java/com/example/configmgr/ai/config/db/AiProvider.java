package com.example.configmgr.ai.config.db;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.apache.commons.lang3.Strings;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.springframework.data.domain.Persistable;

import java.time.LocalDateTime;

/**
 * provider 主档（{@code ai_provider}，一行 = 一个 OpenAI 兼容端点）。
 *
 * <p>
 * 主键由配置域 Redis 发号器在持久化前赋值，不使用数据库 IDENTITY。
 * 本表随其余业务表一起建在 {@code db/migration/V1__schema.sql}（当前唯一的空库基线；
 * {@code ddl-auto=validate} ⇒ 实体不许建表），PostgreSQL 方言见 {@code db/postgresql/V1__schema.sql}。
 *
 * <h2>密钥纪律（设计稿 §3.2 三条硬约束之一）</h2>
 * {@link #keyCipher} 是<b>密文</b>，不进 {@code toString()}、不进 JSON —— 实体{@code @ToString} 默认生成的
 * {@code toString()} 会把整行打出来（日志泄漏面），故显式 {@code @ToString.Exclude}；再加
 * {@code @JsonIgnore} 兜住"哪天有人直接序列化实体"的可能。是否配置了 key 由 {@code keyRef} +
 * {@code keyLast4} 表达，明文/密文一概不出口。
 */
@Getter
@Setter
@ToString
@Entity
@Table(name = "ai_provider")
public class AiProvider implements Persistable<Long> {

    /**
     * key 存放位置：密文在库。
     */
    public static final String KEY_REF_DB = "DB";

    /**
     * key 存放位置：运行时从进程环境读（env 种子行永远是这个值；env key 不落库）。
     */
    public static final String KEY_REF_ENV = "ENV";

    /**
     * key 存放位置：没有可用 key（新建但还没填 key 的行）。
     */
    public static final String KEY_REF_NONE = "NONE";

    /**
     * 来源标签：由 env 种子写入。
     */
    public static final String SOURCE_ENV_SEED = "ENV_SEED";

    /**
     * 来源标签：UI 写入。
     */
    public static final String SOURCE_DB = "DB";

    @Id
    @JsonProperty("id")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long id;

    /**
     * 所属租户（配置读写、缓存与运行时选择都按它过滤）。
     */
    @JsonIgnore
    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @JsonIgnore
    @ToString.Exclude
    @Transient
    private boolean newEntity = true;

    /**
     * 稳定机读名（{@code deepseek} / {@code custom-<n>}）；唯一约束的落点。
     */
    @Column(name = "code", nullable = false, length = 64)
    @JsonProperty("code")
    private String code;

    @Column(name = "display_name", nullable = false, length = 128)
    @JsonProperty("displayName")
    private String displayName;

    /**
     * 唯一支持的协议：内部固定契约，不从写入面接收。
     */
    public static final String PROTOCOL_OPENAI_COMPAT = "OPENAI_COMPAT";

    /**
     * 协议：当前只实现 {@link #PROTOCOL_OPENAI_COMPAT}，由创建路径固定写入，更新路径不可修改。
     *
     * <p>只读回显给配置页展示，不作为用户可选项。
     */
    @Column(name = "protocol", nullable = false, length = 32)
    @JsonProperty("protocol")
    private String protocol = PROTOCOL_OPENAI_COMPAT;

    @ToString.Exclude
    @Column(name = "base_url", nullable = false, length = 512)
    @JsonProperty("baseUrl")
    private String baseUrl;

    @ToString.Exclude
    @Column(name = "completions_path", nullable = false, length = 128)
    @JsonProperty("completionsPath")
    private String completionsPath = "/chat/completions";

    @ToString.Exclude
    @Column(name = "models_path", nullable = false, length = 128)
    @JsonProperty("modelsPath")
    private String modelsPath = "/models";

    /**
     * 信封串 {@code v1.<kid>.<iv>.<ct+tag>}；env 种子行恒为 null。
     */
    @ToString.Exclude
    @JsonIgnore
    @Column(name = "key_cipher", length = 2048)
    private String keyCipher;

    @ToString.Exclude
    @Column(name = "key_last4", length = 8)
    @JsonProperty("keyLast4")
    private String keyLast4;

    /**
     * HMAC-SHA256(KEK, key) 前 16 hex（不是裸 SHA-256：指纹也是运行时缓存键的一部分）。
     *
     * <p>与 {@link #keyCipher} 同理不进 {@code toString()}：指纹虽是单向摘要，但它足以回答
     * "两处 key 是不是同一个"（离线比对即可，无需 KEK），属于 key 的派生材料而非无害元数据。
     */
    @ToString.Exclude
    @Column(name = "key_fingerprint", length = 64)
    @JsonIgnore
    private String keyFingerprint;

    @Column(name = "key_ref", nullable = false, length = 8)
    @JsonProperty("keyRef")
    private String keyRef = KEY_REF_NONE;

    @Column(name = "source", nullable = false, length = 16)
    @JsonProperty("source")
    private String source = SOURCE_DB;

    @Column(name = "enabled", nullable = false)
    @JsonProperty("enabled")
    private boolean enabled = true;

    @Column(name = "sort_order", nullable = false)
    @JsonProperty("sortOrder")
    private int sortOrder;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    @JsonProperty("createdAt")
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    @JsonProperty("updatedAt")
    private LocalDateTime updatedAt;

    /**
     * 是否"有 key 可用"的<b>声明面</b>（真正可解析与否要运行时解一遍，见 AiConfigService）。
     */
    @JsonIgnore
    public boolean isKeyDeclared() {
        return !Strings.CS.equals(KEY_REF_NONE, this.keyRef) && this.keyRef != null;
    }

    @JsonIgnore
    @Override
    public boolean isNew() {
        return this.newEntity;
    }

    @PostLoad
    void markLoaded() {
        this.newEntity = false;
    }

    @PostPersist
    void markPersisted() {
        this.newEntity = false;
    }
}
