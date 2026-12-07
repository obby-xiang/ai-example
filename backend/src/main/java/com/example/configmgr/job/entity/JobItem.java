package com.example.configmgr.job.entity;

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
@Table(name = "job_items",
        uniqueConstraints = @UniqueConstraint(columnNames = {"job_id", "def_code"}))
public class JobItem {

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

    @JsonProperty("status")
    @Column(nullable = false, length = 32)
    private String status = "PENDING";

    @JsonProperty("processed")
    private int processed = 0;

    @JsonProperty("total")
    private int total = 0;
}
