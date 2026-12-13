package com.example.configmgr.task.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
import jakarta.persistence.UniqueConstraint;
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
@Table(name = "tasks", uniqueConstraints = {
        // 唯一性按租户+用户收敛：不同 owner 可以使用相同 AI 幂等键
        @UniqueConstraint(name = "uq_tasks_ai_create_run",
                columnNames = {"tenant_id", "user_id", "ai_create_run"}),
        @UniqueConstraint(name = "uq_tasks_ai_create_key",
                columnNames = {"tenant_id", "user_id", "ai_create_key"})
})
public class Task {

    @JsonProperty("id")
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 任务归属租户；历史无 owner 行保持 null，读取时 fail-closed。
     */
    @JsonIgnore
    @Column(name = "tenant_id")
    private Long tenantId;

    /**
     * 任务归属用户；历史无 owner 行保持 null，读取时 fail-closed。
     */
    @JsonIgnore
    @Column(name = "user_id")
    private Long userId;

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

    /**
     * AI 创建幂等的数据库兜底（{@code settings_json.aiCreateRun} 的镜像列，仅供唯一约束判重）。
     *
     * <p>{@code settings_json} 是 CLOB，不能直接建唯一约束；幂等标记仍按原规格写在
     * {@code settings_json}，这两列只是它的可索引副本。普通（非 AI）创建留 NULL ——
     * 唯一约束允许多个 NULL，不互相阻塞。
     */
    @JsonIgnore
    @Column(name = "ai_create_run", length = 255)
    private String aiCreateRun;

    /**
     * 同 {@link #aiCreateRun}：{@code settings_json.aiCreateKey} 的镜像列（无 runId 时的键级幂等）。
     */
    @JsonIgnore
    @Column(name = "ai_create_key", length = 64)
    private String aiCreateKey;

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
