package com.example.configmgr.ai.tenant;

/**
 * 按<b>记录身份与语言</b>建立可关闭的运行上下文作用域（恢复型异步入口的唯一入口点）。
 *
 * <h2>为什么需要它而不是直接调 {@link RequestContextUtils#useContext(long, long)}</h2>
 * 恢复型入口（启动/运行期扫描、续跑、取消收尾、确认门重试、看门狗、SSE 投递、官方工具线程）
 * 拿到的是一份 {@code RunSnapshot} 或执行信封，身份来自<b>那条记录</b>而不是当前线程：
 * <ul>
 * <li>定时线程上没有请求身份 —— 直接 {@code useContext} 会因"没有值"而无从恢复；</li>
 * <li>池化线程上可能残留上一位调用者的身份 —— 不覆盖就会串身份；</li>
 * <li>记录里的 {@code tenantId/userId} 为 primitive long，任意 long 值（含 0、负数）均为有效身份；
 *     只有身份对象本身为 {@code null} 时才清空线程身份。</li>
 * </ul>
 *
 * <p>作用域建立/恢复的是完整运行上下文（身份 + 语言）：{@link #open(TenantUser, String)} 显式使用记录身份与语言
 * （身份为 {@code null} 表示显式无身份，仍会建立带指定语言的真实作用域）；{@link #open(long, long)}/
 * {@link #open(TenantUser)} 的语言取当前有效值或默认 {@code ZH}；{@link #denied()} 只清身份、不清语言。
 * 作用域只能在建立它的线程关闭（同 {@link RequestContextUtils.SafeCloseable}）；跨线程的任务必须在执行线程里
 * 用同一份快照重新打开，不能把句柄传过去关闭。
 *
 * <h2>嵌套还原</h2>
 * 作用域可嵌套（外层 = 请求/交棒上下文，内层 = 记录上下文）：关闭内层必须回到外层完整上下文，
 * 关闭外层才回到进入前的状态（无旧上下文则清空）。句柄关闭幂等。
 */
public final class RunContextScope {

    private static final Scope NONE = () -> {
    };

    private RunContextScope() {
    }

    /**
     * 可关闭的作用域（{@code close()} 不抛受检异常，可直接用于 try-with-resources）。
     */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {

        @Override
        void close();

    }

    /**
     * 按记录里的身份建立作用域（语言取当前有效值或 {@code ZH}）。
     *
     * <p>primitive long 天然非 null，任意 long 值（含 0、负数）均为有效身份。
     *
     * @param tenantId 记录里的租户
     * @param userId   记录里的用户
     */
    public static Scope open(long tenantId, long userId) {
        RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(tenantId, userId);
        return scope::close;
    }

    /**
     * 按显式完整快照建立作用域：记录身份（{@code null} = 显式无身份）+ 指定语言（经
     * {@link RequestContextUtils#useContext(TenantUser, String)} 归一为 {@code ZH}/{@code EN}）。
     *
     * <p>即使 {@code identity == null} 也必须建立真实作用域以写入指定语言，不走 {@link #denied()} 的空实现快捷路径。
     */
    public static Scope open(TenantUser identity, String language) {
        RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(identity, language);
        return scope::close;
    }

    /**
     * 按已解析的身份建立作用域（语言取当前有效值或 {@code ZH}）；{@code null} = 该记录没有身份（清空线程身份，保留语言）。
     */
    public static Scope open(TenantUser identity) {
        if (identity == null) {
            return denied();
        }
        return open(identity.tenantId(), identity.userId());
    }

    /**
     * <b>显式无身份</b>作用域：只清身份，<b>不清语言</b>；关闭时恢复进入前的完整旧上下文。
     *
     * <p>当前线程本来就没有身份（含原始上下文缺失）时返回无副作用的句柄（常见路径，不额外分配线程状态），
     * 语言与原始缺失形态保持不变。
     */
    public static Scope denied() {
        if (RequestContextUtils.currentOrNull() == null) {
            return NONE;
        }
        RequestContextUtils.SafeCloseable scope =
                RequestContextUtils.useContext((TenantUser) null, RequestContextUtils.currentLocale());
        return scope::close;
    }

    /**
     * 记录身份是否可用于建立作用域。
     *
     * <p>primitive long 天然非 null，任意 long 值（含 0、负数）均为有效身份。
     */
    public static boolean isUsable(long tenantId, long userId) {
        return true;
    }

}
