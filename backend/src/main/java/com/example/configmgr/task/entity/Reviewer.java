package com.example.configmgr.task.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

/**
 * 复核候选人配置项。
 */
@Getter
@Setter
public class Reviewer {

    @JsonProperty("id")
    private String id;

    @JsonProperty("name")
    private String name;
}
