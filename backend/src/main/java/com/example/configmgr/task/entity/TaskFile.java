package com.example.configmgr.task.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
@Table(name = "task_files",
        uniqueConstraints = @UniqueConstraint(columnNames = {"task_id", "def_code", "file_type"}))
public class TaskFile {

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

    @JsonProperty("fileType")
    @Column(name = "file_type", nullable = false, length = 32)
    private String fileType; // TEMPLATE / UPLOAD / EXPORT

    @JsonIgnore
    @Column(name = "storage_path", nullable = false, length = 512)
    private String storagePath;

    @JsonProperty("storageKey")
    public String getStorageKey() {
        return this.storagePath;
    }

    @JsonIgnore
    @Column(name = "original_path", length = 512)
    private String originalPath;

    /**
     * 该 UPLOAD 行的来源上传文件标识（两段上传第一段 {@code POST /api/files} 返回的 {@code fileId}）：
     * 供同页 UNKNOWN 上传按 {@code uploadFileId + coveredDefCodes} 权威对账，不作为草稿恢复依据。
     */
    @JsonProperty("uploadFileId")
    public String getUploadFileId() {
        return this.originalPath;
    }

    @JsonProperty("fileName")
    @Column(name = "file_name", length = 256)
    private String fileName;

    @JsonIgnore
    @Column(name = "unmatched_files_json", columnDefinition = "CLOB")
    private String unmatchedFilesJson;

    @JsonProperty("rowCount")
    @Column(name = "row_count")
    private Integer rowCount;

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
