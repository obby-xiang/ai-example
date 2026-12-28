package com.example.configmgr.ai.web;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.collections4.CollectionUtils;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@code start_review} 确认提交的白名单载荷。
 *
 * <p>只接受用户为当前复核动作选择的 {@code reviewerId} 十进制正整数字符串；任务号只取当前权威运行
 * 上下文，不接受请求载荷携带。白名单之外的字段与
 * 非文本 {@code reviewerId} 类型错误被显式记录并由确认门拒绝，不静默丢弃或强制转换。
 */
public final class ReviewSubmission {

    private String reviewerId;

    @JsonIgnore
    private boolean reviewerIdTypeInvalid;

    @JsonIgnore
    private final Set<String> unknownFields = new LinkedHashSet<>();

    public ReviewSubmission() {
    }

    public ReviewSubmission(String reviewerId) {
        this.reviewerId = reviewerId;
    }

    @JsonProperty("reviewerId")
    public void setReviewerId(JsonNode value) {
        if (value == null || value.isNull()) {
            this.reviewerId = null;
            return;
        }
        if (!value.isTextual()) {
            this.reviewerIdTypeInvalid = true;
            this.reviewerId = null;
            return;
        }
        this.reviewerId = value.asText();
    }

    @JsonAnySetter
    public void captureUnknownField(String name, Object value) {
        this.unknownFields.add(name);
    }

    @JsonIgnore
    public String reviewerId() {
        return this.reviewerId;
    }

    @JsonIgnore
    public boolean hasReviewerIdTypeError() {
        return this.reviewerIdTypeInvalid;
    }

    @JsonIgnore
    public boolean hasUnknownFields() {
        return CollectionUtils.isNotEmpty(this.unknownFields);
    }

    @Override
    public String toString() {
        return "ReviewSubmission[reviewerId=" + this.reviewerId + "]";
    }
}
