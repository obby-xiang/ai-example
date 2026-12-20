package com.example.configmgr.data.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * 本轮 PRECHECK 的临时引用值索引：按作业隔离，正常退出或下一轮/启动对账清理。
 */
@Getter
@Setter
@Entity
@Table(name = "precheck_reference_values",
        uniqueConstraints = @UniqueConstraint(columnNames = {"job_id", "source_type", "source_row_id", "field_code"}))
public class PrecheckReferenceValue {

    public static final String SOURCE_PUBLISHED = "PUBLISHED";

    public static final String SOURCE_STAGED = "STAGED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "source_type", nullable = false, length = 16)
    private String sourceType;

    @Column(name = "source_row_id", nullable = false)
    private Long sourceRowId;

    @Column(name = "def_code", nullable = false, length = 64)
    private String defCode;

    @Column(name = "field_code", nullable = false, length = 64)
    private String fieldCode;

    @Column(name = "field_value", nullable = false, columnDefinition = "CLOB")
    private String fieldValue;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
}
