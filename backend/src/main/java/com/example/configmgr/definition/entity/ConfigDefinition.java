package com.example.configmgr.definition.entity;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.ConstraintMode;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@Entity
@Table(name = "config_definitions")
public class ConfigDefinition {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("code")
    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @JsonProperty("name")
    @Column(nullable = false, length = 128)
    private String name;

    @JsonProperty("level")
    @Column(nullable = false, length = 16)
    @Enumerated(EnumType.STRING)
    private ConfigLevel level;

    @JsonProperty("description")
    @Column(length = 512)
    private String description;

    @JsonProperty("sortOrder")
    @Column(name = "sort_order")
    private int sortOrder = 0;

    @JsonProperty("deps")
    @Column(length = 64)
    private String deps;

    @JsonProperty("keyword")
    @Column(length = 512)
    private String keyword;

    // 单向一对多：config_fields.def_code = config_definitions.code。
    // 不能用 mappedBy（mappedBy 只能指向实体关联属性，指向标量字段会导致
    // Hibernate 6.6 集合加载时参数类型推断错误）；FK 由业务代码显式写入 def_code。
    @JsonProperty("fields")
    @OneToMany(fetch = FetchType.EAGER, cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "def_code", referencedColumnName = "code",
            insertable = false, updatable = false,
            foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT))
    @OrderBy("sortOrder ASC")
    private List<ConfigField> fields = new ArrayList<>();

    @CreationTimestamp
    @JsonProperty(value = "createdAt", access = JsonProperty.Access.READ_ONLY)
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @JsonProperty(value = "updatedAt", access = JsonProperty.Access.READ_ONLY)
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    public enum ConfigLevel {
        GLOBAL, COUNTRY, TAX_UNIT
    }
}
