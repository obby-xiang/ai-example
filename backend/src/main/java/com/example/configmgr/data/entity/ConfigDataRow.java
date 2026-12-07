package com.example.configmgr.data.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "config_data_rows",
        uniqueConstraints = @UniqueConstraint(columnNames = {"def_code", "scope_type", "scope_key", "row_key"}))
public class ConfigDataRow {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("defCode")
    @Column(name = "def_code", nullable = false, length = 64)
    private String defCode;

    @JsonProperty("scopeType")
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType = "GLOBAL"; // GLOBAL/COUNTRY/TAX_UNIT

    @JsonProperty("scopeKey")
    @Column(name = "scope_key", length = 64)
    private String scopeKey;

    @JsonProperty("rowKey")
    @Column(name = "row_key", nullable = false, length = 256)
    private String rowKey;

    @JsonProperty("dataJson")
    @Column(name = "data_json", nullable = false, columnDefinition = "CLOB")
    private String dataJson;

    @JsonProperty("version")
    @Version
    private Long version = 1L;

    @JsonProperty("createdAt")
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @JsonProperty("updatedAt")
    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
