package com.example.configmgr.ai.run;

/**
 * 会话 claim 的续租结论。
 *
 * <ul>
 * <li>{@link Status#RENEWED}：续租成功，{@code token} 为同 owner/fence、{@code expiresAt} 已前移的新句柄；</li>
 * <li>{@link Status#LOST}：已确定被接管/过期，调用方必须停止写入；</li>
 * <li>{@link Status#UNAVAILABLE}：这一拍状态不可确认，只读并允许下一拍有界重试。</li>
 * </ul>
 */
public record ClaimRenewal(Status status, ClaimToken token) {

    /**
     * 续租三态。
     */
    public enum Status {

        RENEWED, LOST, UNAVAILABLE

    }

}
