package com.example.configmgr.ai.run;

import java.io.IOException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

import com.example.configmgr.ai.context.ContextOverflow;
import com.example.configmgr.ai.memory.ReasoningReplayMissingException;
import com.example.configmgr.ai.observe.LogSampling;
import lombok.extern.slf4j.Slf4j;
import com.example.configmgr.common.ErrorCodes;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/**
 * 上游错误的<b>唯一分类点</b>（第 10 项）：先看异常类型与 HTTP 状态，最后才看 finishReason。
 *
 * <h2>为什么不再靠消息子串</h2>
 * 把 {@code reset} / {@code closed} / {@code premature} 之类的字面量当成"断流"判据时 ——
 * 上游换个措辞就漏判，而一句无关的报错里碰巧含 {@code closed} 又会被误判成可重试。
 * 现在：<b>HTTP 状态优先于异常类型，异常类型优先于消息文本</b>；文本判据只保留上下文越窗
 * （各网关无统一错误码，见 {@code ContextOverflow}）。空流只认已结构化的
 * {@link StreamViolationException#INCOMPLETE} 等断流事实，泛化 {@link IllegalArgumentException}
 * 不再推断空流（不能证明上游流曾经建立，也不能证明是瞬时故障）。
 *
 * <h2>重试边界（只有一层）</h2>
 * 流式调用链（{@code OpenAiChatModel#stream}）<b>本身不重试</b>：{@code RetryTemplate}
 * 只包住非流式的 {@code internalCall}。因此本分类器只服务 {@code runAttempts} 这一层有界重试，
 * 不引入第二个重试环：
 * <ul>
 * <li>{@code 400/401/403/404/409/422}（以及其它未列 4xx）⇒ 不重试：同一份请求再发一次只会再被拒；</li>
 * <li>{@code 408/429/5xx} 与网络层（{@link IOException}/{@link ResourceAccessException}/
 * {@code WebClientRequestException}/{@link TimeoutException}/<b>Netty 超时族</b>
 * {@code io.netty.handler.timeout.TimeoutException}）⇒ 可重试，次数由
 * {@code app.ai.resilience.max-attempts} 封顶；</li>
 * <li>{@code 429} 额外携带 {@code Retry-After}（秒或 HTTP-date），由退避层取
 * max(指数退避, Retry-After)，并按"未产出 / 无副作用 / 剩余预算"裁剪（见 {@link RetryBackoff}）；</li>
 * <li>类型未知的异常 ⇒ 不重试（未证明是瞬时故障，重试只会拖长用户等待）。</li>
 * </ul>
 *
 * <p>另：<b>批次2 / Task 4 Step 6</b> 把"开流前零副作用瞬时失败"的有界重试写成口径（判定仍在
 * {@code ResilientChatService#runAttempts}，本类只负责<b>分类</b>）：
 * <b>可重试</b> = 可重试类别 ∧ 本次尝试零产出（正文/思考都没出帧）∧ 零副作用（工具没开始执行、
 * 台账无新增执行记录）∧ 还有下一次尝试额度 ∧ 本段预算未耗尽。于是"开流前"的瞬时失败最多按
 * {@code app.ai.resilience.max-attempts} 重试，而<b>已出帧/已有副作用</b>的同一类错误一次都不重试
 * （它们走派生码 {@code *_AFTER_PARTIAL} / {@code *_AFTER_TOOL_SIDE_EFFECT} 如实失败）。
 *
 * <h2>200 里的错误</h2>
 * 网关/兼容层可能用 HTTP 200 + 错误体返回错误。这类异常带 2xx 状态 ⇒ 归
 * {@link ErrorCodes#UPSTREAM_STREAM_ERROR} 且不重试（协议异常，不是瞬时故障）。
 */
@Slf4j
public final class UpstreamErrorClassifier {

    private UpstreamErrorClassifier() {
    }

    /**
     * 分类结论。
     *
     * @param code             终帧/重试帧使用的已登记错误码
     * @param retryable        是否属于"可重试类别"（还须再过未产出/无副作用/有下次/预算四关）
     * @param retryAfterMillis 上游 {@code Retry-After}（仅 429 可能非空；null = 没给或不可解析）
     * @param httpStatus       响应状态（仅状态类异常非空；便于日志/诊断）
     */
    public record Outcome(String code, boolean retryable, Long retryAfterMillis, Integer httpStatus) {
    }

    /**
     * finishReason 的四种语义（{@code null} = 本轮没收到任何 finishReason）。
     */
    public enum Finish {

        /**
         * 正常收尾（含 {@code stop} 与无法识别但上游已声明终态的值）。
         */
        STOP,

        /**
         * 达到输出上限：已有正文保留，但必须标记 truncated。
         */
        LENGTH,

        /**
         * 被安全策略拦截：明确失败。
         */
        CONTENT_FILTER,

        /**
         * 模型要调工具：若这是<b>最后</b>一个 finishReason，说明流没走完。
         */
        TOOL_CALLS,

        /**
         * 上游声明了终态，但值不在已知集合内：仍按完成处理（不重试、不截断）。
         */
        UNKNOWN;

        /**
         * 是否可作为"本轮完整结束"的终帧。
         */
        public boolean terminal() {
            return this != TOOL_CALLS;
        }

        /**
         * 是否应给已有正文打 truncated 标记。
         */
        public boolean truncated() {
            return this == LENGTH;
        }

    }

    /**
     * 把任意异常归类成 {@link Outcome}。
     *
     * @param error 上游/管道抛出的异常
     */
    public static Outcome classify(Throwable error) {
        if (error instanceof ReasoningReplayMissingException) {
            return new Outcome(ErrorCodes.AI_REASONING_REPLAY_MISSING, false, null, null);
        }
        if (error instanceof StreamViolationException violation) {
            return new Outcome(violation.getCode(), violation.isBrokenStream(), null, null);
        }
        Integer status = httpStatus(error);
        if (status != null) {
            // 越窗是 400 的一个产品语义子类：必须排在"其它 4xx 一律不重试"之前
            if (status == 400 && ContextOverflow.isMatched(responseBody(error))) {
                return new Outcome(ErrorCodes.CONTEXT_OVERFLOW, false, null, status);
            }
            return byStatus(status, retryAfterMillis(error, status));
        }
        if (ContextOverflow.isMatched(error.getMessage(), causeMessage(error))) {
            return new Outcome(ErrorCodes.CONTEXT_OVERFLOW, false, null, null);
        }
        if (isNetworkFailure(error)) {
            return new Outcome(ErrorCodes.UPSTREAM_CONNECTION_BROKEN, true, null, null);
        }
        if (hasCause(error, TransientAiException.class)) {
            return new Outcome(ErrorCodes.UPSTREAM_UNAVAILABLE, true, null, null);
        }
        if (hasCause(error, NonTransientAiException.class)) {
            return new Outcome(ErrorCodes.UPSTREAM_REJECTED, false, null, null);
        }
        return new Outcome(ErrorCodes.UPSTREAM_STREAM_ERROR, false, null, null);
    }

    /**
     * finishReason 归一：大小写/连字符不敏感；空白 = 本轮没收到终帧。
     */
    public static Finish finishOf(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String value = Strings.CS.replace(StringUtils.lowerCase(StringUtils.trim(raw), Locale.ROOT), "-", "_");
        return switch (value) {
            case "stop" -> Finish.STOP;
            case "length" -> Finish.LENGTH;
            case "content_filter" -> Finish.CONTENT_FILTER;
            case "tool_calls", "tool_call" -> Finish.TOOL_CALLS;
            default -> Finish.UNKNOWN;
        };
    }

    // ── 状态 / 头 / 体 ──────────────────────────────────────────────────────

    private static Outcome byStatus(int status, Long retryAfterMillis) {
        if (status == 429) {
            return new Outcome(ErrorCodes.UPSTREAM_RATE_LIMITED, true, retryAfterMillis, status);
        }
        if (status == 408 || (status >= 500 && status <= 599)) {
            return new Outcome(ErrorCodes.UPSTREAM_UNAVAILABLE, true, null, status);
        }
        if (status == 401 || status == 403) {
            return new Outcome(ErrorCodes.UPSTREAM_AUTH_FAILED, false, null, status);
        }
        if (status >= 400 && status <= 499) {
            return new Outcome(ErrorCodes.UPSTREAM_REJECTED, false, null, status);
        }
        // 1xx/2xx/3xx 却以异常形态出现：200-error / 协议异常，不是瞬时故障
        return new Outcome(ErrorCodes.UPSTREAM_STREAM_ERROR, false, null, status);
    }

    /**
     * 异常链里的 HTTP 状态（响应式 {@code WebClient} 与阻塞式 {@code RestClient} 同口径）。
     */
    static Integer httpStatus(Throwable error) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            if (cause instanceof WebClientResponseException web) {
                return web.getStatusCode().value();
            }
            if (cause instanceof RestClientResponseException rest) {
                return rest.getStatusCode().value();
            }
        }
        return null;
    }

    /**
     * {@code Retry-After} 只对 429 有意义（本轮范围），值交给退避层做预算裁剪。
     */
    static Long retryAfterMillis(Throwable error, int status) {
        if (status != 429) {
            return null;
        }
        return parseRetryAfter(headerFirst(error, HttpHeaders.RETRY_AFTER), Instant.now());
    }

    /**
     * {@code Retry-After} 的两种合法形态：非负整数秒、或 HTTP-date。
     *
     * @return 毫秒；缺失/非法 = null；过去时刻 = 0（立即重试，不再额外等待）
     */
    static Long parseRetryAfter(String raw, Instant now) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String value = StringUtils.trim(raw);
        long seconds = NumberUtils.toLong(value, Long.MIN_VALUE);
        if (seconds != Long.MIN_VALUE) {
            if (seconds < 0L) {
                return null;
            }
            if (seconds > Long.MAX_VALUE / 1_000L) {
                log.warn("retry-after seconds overflow chars={} (treated as absent)", StringUtils.length(value));
                return null;
            }
            return seconds * 1_000L;
        }
        try {
            ZonedDateTime at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            long millis = at.toInstant().toEpochMilli() - now.toEpochMilli();
            return Math.max(0L, millis);
        } catch (DateTimeParseException ex) {
            if (LogSampling.canAcquire("retry-after-parse-failed")) {
                log.warn("retry-after is neither seconds nor HTTP-date chars={} (treated as absent)",
                        StringUtils.length(value), ex);
            }
            return null;
        }
    }

    private static String headerFirst(Throwable error, String name) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            HttpHeaders headers = headers(cause);
            String value = headers.getFirst(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static HttpHeaders headers(Throwable error) {
        if (error instanceof WebClientResponseException web) {
            return ObjectUtils.getIfNull(web.getHeaders(), HttpHeaders.EMPTY);
        }
        if (error instanceof RestClientResponseException rest) {
            return ObjectUtils.getIfNull(rest.getResponseHeaders(), HttpHeaders.EMPTY);
        }
        return HttpHeaders.EMPTY;
    }

    private static String responseBody(Throwable error) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            if (cause instanceof WebClientResponseException web) {
                return web.getResponseBodyAsString();
            }
            if (cause instanceof RestClientResponseException rest) {
                return rest.getResponseBodyAsString();
            }
        }
        return null;
    }

    // ── 异常类型判定 ────────────────────────────────────────────────────────

    /**
     * 网络层失败 = {@link IOException} 族（含 {@code SocketException}/{@code EOFException}/
     * reactor {@code PrematureCloseException}）、Spring 的 {@link ResourceAccessException}、
     * 反应式 {@code WebClientRequestException}（本模块不直接依赖 webflux，按类名登记）、
     * <b>Netty 超时族</b>（{@link #isNettyTimeout}）以及 {@link TimeoutException}。
     *
     * <p>按<b>类型/因果链</b>判定，不看消息文本。
     *
     * <p><b>已知瞬态逐个分类（批次2 / Task 4 Step 7）</b>：这张清单是<b>穷举</b>的 ——
     * 每一条都有名字、都能单独写用例；不在这张单子上的类型一律落到
     * {@code UPSTREAM_STREAM_ERROR}（不重试）。<b>未知桶不放开</b>：把"没证明是瞬时的异常"整桶
     * 改成可重试，等于让一次协议错误/程序缺陷被重放两次，用户等待翻倍而成功率不涨。
     */
    static boolean isNetworkFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            if (cause instanceof IOException || cause instanceof ResourceAccessException
                    || cause instanceof TimeoutException) {
                return true;
            }
            if (isWebClientRequestException(cause)) {
                return true;
            }
            if (isNettyTimeout(cause)) {
                return true;
            }
        }
        return false;
    }

    /**
     * <b>Netty 超时族</b>（已知瞬态，单独成条）：{@code io.netty.handler.timeout.TimeoutException}
     * 及其子类（{@code ReadTimeoutException} / {@code WriteTimeoutException}）。
     *
     * <p>为什么<b>必须单独判</b>：它们继承的是 {@code io.netty.handler.timeout.TimeoutException}
     * → {@code io.netty.channel.ChannelException} → {@code RuntimeException}，
     * <b>不是</b> {@link java.util.concurrent.TimeoutException}，也不在 {@link IOException} 族里。
     * 走"按类型判"的既有清单会把它落到未知桶（{@code UPSTREAM_STREAM_ERROR}、不重试）——
     * 而它恰恰是"读超时/连接被对端关掉"这一最常见的瞬时故障（开流前零副作用，重试一次即可能成功）。
     *
     * <p>按<b>父类名</b>判定（子类名不可穷举，且本模块不依赖 netty 类型）。
     */
    static boolean isNettyTimeout(Throwable error) {
        for (Class<?> type = error.getClass(); type != null; type = type.getSuperclass()) {
            if (Objects.equals(NETTY_TIMEOUT_TYPE, type.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code io.netty.handler.timeout.TimeoutException} 的类名（本模块不依赖 netty）。
     */
    private static final String NETTY_TIMEOUT_TYPE = "io.netty.handler.timeout.TimeoutException";

    private static boolean isWebClientRequestException(Throwable error) {
        for (Class<?> type = error.getClass(); type != null; type = type.getSuperclass()) {
            if (Objects.equals("org.springframework.web.reactive.function.client.WebClientRequestException",
                    type.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static String causeMessage(Throwable error) {
        for (Throwable cause = error; cause != null; cause = next(cause)) {
            if (cause.getMessage() != null) {
                return cause.getMessage();
            }
        }
        return null;
    }

    /**
     * 防自环：异常链理论上不应成环，但自定义异常可能把 cause 指向自己。
     */
    private static Throwable next(Throwable cause) {
        Throwable parent = cause.getCause();
        return parent == cause ? null : parent;
    }

}
