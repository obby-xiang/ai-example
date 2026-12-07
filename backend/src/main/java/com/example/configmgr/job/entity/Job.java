package com.example.configmgr.job.entity;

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
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@Entity
@Table(name = "jobs")
public class Job {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("taskId")
    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @JsonProperty("jobType")
    @Column(name = "job_type", nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private JobType jobType;

    @JsonProperty("status")
    @Column(nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private JobStatus status = JobStatus.PENDING;

    @JsonProperty("progress")
    private int progress = 0;

    @JsonProperty("total")
    private int total = 0;

    @JsonProperty("errorCount")
    @Column(name = "error_count")
    private int errorCount = 0;

    @JsonProperty("warningCount")
    @Column(name = "warning_count")
    private int warningCount = 0;

    @JsonProperty("resultJson")
    @Column(name = "result_json", columnDefinition = "CLOB")
    private String resultJson;

    // 单向一对多：job_items.job_id = jobs.id（同 ConfigDefinition 原因，不用 mappedBy 标量）
    @JsonProperty("items")
    @OneToMany(fetch = FetchType.EAGER, cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "job_id", referencedColumnName = "id",
            insertable = false, updatable = false,
            foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT))
    private List<JobItem> items = new ArrayList<>();

    @JsonProperty("createdAt")
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @JsonProperty("startedAt")
    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @JsonProperty("finishedAt")
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @JsonProperty("cancelVersion")
    @Column(name = "cancel_version", nullable = false)
    private long cancelVersion = 0L;

    public enum JobType {EXPORT, PRECHECK, IMPORT, PUBLISH}

    public enum JobStatus {PENDING, RUNNING, COMPLETED, FAILED, CANCELLED}
}
