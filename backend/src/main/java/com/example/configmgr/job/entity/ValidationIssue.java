package com.example.configmgr.job.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "validation_issues")
public class ValidationIssue {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("jobId")
    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @JsonProperty("defCode")
    @Column(name = "def_code", nullable = false, length = 64)
    private String defCode;

    @JsonProperty("rowKey")
    @Column(name = "row_key", length = 256)
    private String rowKey;

    @JsonProperty("fieldCode")
    @Column(name = "field_code", length = 64)
    private String fieldCode;

    @JsonProperty("severity")
    @Column(nullable = false, length = 16)
    @Enumerated(EnumType.STRING)
    private Severity severity;

    @JsonProperty("message")
    @Column(nullable = false, length = 1024)
    private String message;

    @JsonProperty("rowIndex")
    @Column(name = "row_index")
    private Integer rowIndex;

    public enum Severity {ERROR, WARNING, INFO}
}
