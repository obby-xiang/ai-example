package com.example.configmgr.ai.tenant;

import com.alibaba.ttl.TransmittableThreadLocal;

/**
 * AI 对话域的<b>运行上下文</b>（线程级，可跨线程传播）：不可变身份 + 语言（{@code ZH}/{@code EN}，默认 {@code ZH}）。
 *
 * <h2>为什么用 {@link TransmittableThreadLocal}</h2>
 * 身份与语言在 HTTP 边界建立，但一轮对话的执行体跑在平台线程池上（挂起池 / 续跑触发池 / 定时器）。
 * 普通 {@code ThreadLocal} 过不了池边界，{@code InheritableThreadLocal} 只在创建线程时复制一次，
 * 池化线程会带着第一次捕获的上下文服务后续所有请求 —— 串身份/串语言。TTL 允许提交侧抓完整快照、
 * 执行侧回放，是后续统一执行器装饰（{@code TtlRunnable}/{@code TtlExecutors}）的同一份基座。
 *
 * <h2>作用域语义</h2>
 * {@link #useContext(long, long)} 与 {@link #useContext(TenantUser, String)} 返回 {@link SafeCloseable}，
 * 配合 try-with-resources：
 * <ul>
 * <li><b>嵌套还原</b>：关闭时恢复进入前的完整旧上下文（身份与语言），而不是清空；</li>
 * <li><b>无旧值清理</b>：进入前没有上下文时，关闭必须<b>清空</b>线程绑定 —— 池化线程上残留上下文
 * 会让下一位使用者以别人的身份/语言执行；</li>
 * <li><b>幂等关闭</b>：重复关闭是空操作，不得第二次回写"旧值"（那会覆盖后来新开的作用域）；</li>
 * <li><b>跨线程关闭拒绝</b>：作用域只能由开它的线程关闭；别的线程关它直接失败且不改动。</li>
 * </ul>
 *
 * <h2>原始缺失与默认化快照</h2>
 * 原始上下文缺失（线程绑定为 {@code null}）与"存在但无身份"（{@code identity == null}、语言非空）必须区分：
 * {@link #snapshot()} 为任务提交返回语言已归一为 {@code ZH}/{@code EN} 的完整快照；作用域保存的旧值始终是
 * 进入前的原始上下文（可能为 {@code null}），关闭时原样恢复/清理，不用默认化后的
 * {@code RequestContext(null, ZH)} 冒充原始旧值。
 *
 * <h2>fail-closed</h2>
 * {@link #getTenantId()}/{@link #getUserId()}/{@link #require()} 在没有身份时抛 {@link IllegalStateException}。
 * <b>没有默认租户，也没有默认用户</b> —— "取不到就当默认值"是跨身份读写的最短路径。
 * {@link #currentLocale()} 始终非空：原始上下文缺失时固定回落 {@code ZH}。
 */
public final class RequestContextUtils {

    private static final TransmittableThreadLocal<RequestContext> HOLDER = new TransmittableThreadLocal<>();

    private RequestContextUtils() {
    }

    /**
     * 当前身份；缺失即失败（不回落默认身份）。
     */
    public static TenantUser require() {
        RequestContext context = HOLDER.get();
        if (context == null || context.identity() == null) {
            throw new IllegalStateException("Tenant/user identity context is required; establish it through HTTP identity headers or useContext");
        }
        return context.identity();
    }

    /**
     * 当前身份；缺失返回 {@code null}（只供"可选登记"类调用方，业务判定必须用 {@link #require()}）。
     */
    public static TenantUser currentOrNull() {
        RequestContext context = HOLDER.get();
        return context == null ? null : context.identity();
    }

    public static long getTenantId() {
        return require().tenantId();
    }

    public static long getUserId() {
        return require().userId();
    }

    /**
     * 当前语言：{@code ZH}/{@code EN}；原始上下文缺失时固定回落 {@code ZH}。
     */
    public static String currentLocale() {
        RequestContext context = HOLDER.get();
        return context == null ? RequestContext.DEFAULT_LANGUAGE : context.language();
    }

    /**
     * 任务提交用的完整上下文快照：身份取当前值（缺失为 {@code null}），语言取 {@link #currentLocale()}
     * （原始缺失归一为 {@code ZH}）。
     *
     * <p>快照会把缺失语言默认化，不能作为作用域的"原始旧值"；作用域内部保存的是进入前的原始上下文。
     */
    public static RequestContext snapshot() {
        return new RequestContext(currentOrNull(), currentLocale());
    }

    /**
     * 建立身份作用域（语言取当前有效值或 {@code ZH}；必须在同一线程关闭）。
     * 任意 long 值（含 0、负数）均为有效身份。
     *
     * @param tenantId 租户 id
     * @param userId   用户 id
     */
    public static SafeCloseable useContext(long tenantId, long userId) {
        return useContext(new TenantUser(tenantId, userId), currentLocale());
    }

    /**
     * 一次建立完整上下文作用域：{@code identity} 可为 {@code null}（显式无身份），
     * {@code language} 按 {@link RequestContext#normalizeLanguage(String)} 归一为 {@code ZH}/{@code EN}。
     * 关闭时恢复进入前完整旧上下文；必须在同一线程关闭。
     *
     * @param identity 当前运行身份；{@code null} 表示显式无身份
     * @param language 语言（{@code ZH}/{@code EN}；缺失、空白或未知值归一为 {@code ZH}）
     */
    public static SafeCloseable useContext(TenantUser identity, String language) {
        RequestContext previous = HOLDER.get();
        HOLDER.set(new RequestContext(identity, language));
        return new SafeCloseable(previous);
    }

    /**
     * 作用域句柄：关闭即恢复进入前的完整上下文（身份与语言；无旧上下文则清空）。
     *
     * <p>
     * 实现 {@link AutoCloseable} 且 {@link #close()} 不抛受检异常，因此可直接用于
     * try-with-resources。
     */
    public static final class SafeCloseable implements AutoCloseable {

        private final RequestContext previous;

        private final long ownerThreadId;

        private volatile boolean closed;

        private SafeCloseable(RequestContext previous) {
            this.previous = previous;
            this.ownerThreadId = Thread.currentThread().threadId();
        }

        @Override
        public void close() {
            if (this.closed) {
                return;
            }
            if (Thread.currentThread().threadId() != this.ownerThreadId) {
                throw new IllegalStateException("A request context scope must be closed by its creating thread: owner="
                        + this.ownerThreadId + " current=" + Thread.currentThread().threadId());
            }
            // 先置位再回写：重复关闭不得第二次回写“旧值”（会覆盖后来新开的作用域）。
            this.closed = true;
            if (this.previous == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(this.previous);
            }
        }

    }

}
