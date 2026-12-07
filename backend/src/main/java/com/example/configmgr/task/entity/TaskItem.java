package com.example.configmgr.task.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
@Table(name = "task_items",
        uniqueConstraints = @UniqueConstraint(columnNames = {"task_id", "def_code"}))
public class TaskItem {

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

    @JsonProperty("sortOrder")
    @Column(name = "sort_order")
    private int sortOrder = 0;

    @JsonProperty("status")
    @Column(nullable = false, length = 32)
    private String status = "PENDING";
    // PENDING / READY / CHECKING / CHECKED / IMPORTING / IMPORTED / PUBLISHING / PUBLISHED / FAILED
}
