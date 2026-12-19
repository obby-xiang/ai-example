package com.example.configmgr.task.entity;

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
import jakarta.persistence.Version;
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
@Table(name = "tasks")
public class Task {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonProperty("type")
    @Column(nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private TaskType type;

    @JsonProperty("title")
    @Column(nullable = false, length = 256)
    private String title;

    @JsonProperty("currentStep")
    @Column(name = "current_step", nullable = false, length = 64)
    private String currentStep;

    @JsonProperty("status")
    @Column(nullable = false, length = 32)
    @Enumerated(EnumType.STRING)
    private TaskStatus status = TaskStatus.ACTIVE;

    @JsonProperty("settingsJson")
    @Column(name = "settings_json", columnDefinition = "CLOB")
    private String settingsJson;

    @JsonProperty("reviewerId")
    @Column(name = "reviewer_id")
    private Long reviewerId;

    @JsonProperty("reviewerName")
    @Column(name = "reviewer_name", length = 128)
    private String reviewerName;

    @JsonProperty("reviewStatus")
    @Column(name = "review_status", length = 32)
    @Enumerated(EnumType.STRING)
    private ReviewStatus reviewStatus;

    @JsonProperty("reviewedAt")
    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    @JsonProperty("rejectReason")
    @Column(name = "reject_reason", length = 1024)
    private String rejectReason;

    @JsonProperty("rejectedAt")
    @Column(name = "rejected_at")
    private LocalDateTime rejectedAt;

    @JsonProperty("rejectedImportJobId")
    @Column(name = "rejected_import_job_id")
    private Long rejectedImportJobId;

    @JsonProperty("submitterId")
    @Column(name = "submitter_id")
    private Long submitterId;

    @JsonProperty("reviewPrecheckJobId")
    @Column(name = "review_precheck_job_id")
    private Long reviewPrecheckJobId;

    @JsonProperty("reviewImportJobId")
    @Column(name = "review_import_job_id")
    private Long reviewImportJobId;

    @JsonProperty("version")
    @Version
    private Long version = 1L;

    // 单向一对多：task_items.task_id = tasks.id（同 ConfigDefinition 原因，不用 mappedBy 标量）
    @JsonProperty("items")
    @OneToMany(fetch = FetchType.EAGER, cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "task_id", referencedColumnName = "id",
            insertable = false, updatable = false,
            foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT))
    @OrderBy("sortOrder ASC")
    private List<TaskItem> items = new ArrayList<>();

    @JsonProperty("createdAt")
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @JsonProperty("updatedAt")
    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    public enum TaskType {EXPORT, IMPORT}

    public enum TaskStatus {ACTIVE, COMPLETED, CANCELLED, FAILED}
}
