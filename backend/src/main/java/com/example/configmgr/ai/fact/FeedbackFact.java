package com.example.configmgr.ai.fact;

import java.time.Instant;

/**
 * 用户对某条消息的赞踩事实；只引用 messageId，不复制正文。
 */
public record FeedbackFact(String feedbackId, String messageId, int rating, String reasonCode,
                           Instant createdAt) {
}
