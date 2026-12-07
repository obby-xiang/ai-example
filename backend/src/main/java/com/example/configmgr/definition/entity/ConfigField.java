package com.example.configmgr.definition.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "config_fields",
        uniqueConstraints = @UniqueConstraint(columnNames = {"def_code", "code"}))
public class ConfigField {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("defCode")
    @Column(name = "def_code", nullable = false, length = 64)
    private String defCode;

    @JsonProperty("code")
    @Column(nullable = false, length = 64)
    private String code;

    @JsonProperty("label")
    @Column(nullable = false, length = 128)
    private String label;

    @JsonProperty("fieldType")
    @Column(name = "field_type", nullable = false, length = 16)
    @Enumerated(EnumType.STRING)
    private FieldType fieldType;

    @JsonProperty("required")
    @Column(nullable = false)
    private boolean required = false;

    // JSON 字段名固定为 key（Lombok getter 为 isKey()，避免隐式命名漂移）。
    @JsonProperty("key")
    @Column(name = "is_key", nullable = false)
    private boolean isKey = false;

    @JsonProperty("sortOrder")
    @Column(name = "sort_order")
    private int sortOrder = 0;

    @JsonProperty("optionsJson")
    @Column(name = "options_json", columnDefinition = "CLOB")
    private String optionsJson; // JSON array [{value, label}] for ENUM values or STRING suggestions

    @JsonProperty("refDefCode")
    @Column(name = "ref_def_code", length = 64)
    private String refDefCode;

    @JsonProperty("refFieldCode")
    @Column(name = "ref_field_code", length = 64)
    private String refFieldCode;

    public enum FieldType {
        STRING, NUMBER, DATE, ENUM, BOOLEAN, REFERENCE
    }
}
