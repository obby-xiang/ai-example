package com.example.configmgr.ai.fact;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 可进入模型/UI 投影的最小待决卡视图：投影文本只含 id、type、status；
 * turnId 仅供投影构建做待决轮保护，不进入模型正文，也不对外序列化。
 */
public record PendingCard(String id, String type, PendingStatus status, @JsonIgnore String turnId) {

    public PendingCard(String id, String type, PendingStatus status) {
        this(id, type, status, null);
    }
}
