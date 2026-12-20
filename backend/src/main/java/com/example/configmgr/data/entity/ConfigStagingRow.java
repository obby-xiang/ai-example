package com.example.configmgr.data.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "config_staging_rows")
public class ConfigStagingRow {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("taskId")
    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @JsonProperty("defCode")
    @Column(name = "def_code", nullable = false, length = 64)
    private String defCode;

    @JsonProperty("opType")
    @Column(name = "op_type", nullable = false, length = 16)
    private String opType = "UPSERT"; // UPSERT/DELETE

    @JsonProperty("rowKey")
    @Column(name = "row_key", nullable = false, length = 256)
    private String rowKey;

    @JsonProperty("scopeType")
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType = "GLOBAL";

    @JsonProperty("scopeKey")
    @Column(name = "scope_key", length = 64)
    private String scopeKey;

    @JsonProperty("dataJson")
    @Column(name = "data_json", nullable = false, columnDefinition = "CLOB")
    private String dataJson;

    @JsonProperty("status")
    @Column(nullable = false, length = 16)
    private String status = "STAGED"; // STAGED/PUBLISHED/FAILED

    /**
     * 预检暂存时对应已发布行的版本号；null 表示快照时为新增行。用于发布时并发冲突检测。
     */
    @JsonProperty("baseVersion")
    @Column(name = "base_version")
    private Long baseVersion;

    /**
     * 源 Excel 行号（1-based，表头为第 1 行，首个数据行为 2）；保留重复主键与引用问题的源行定位。
     */
    @JsonProperty("sourceRowIndex")
    @Column(name = "source_row_index")
    private Integer sourceRowIndex;

    /**
     * 预检暂存时间（不再表示 IMPORT 时刻）；REPLACE 范围删除的并发保护起点随之落在预检阶段。
     */
    @JsonProperty("createdAt")
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
}
