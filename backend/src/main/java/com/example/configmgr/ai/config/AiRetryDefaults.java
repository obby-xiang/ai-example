package com.example.configmgr.ai.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.retry.RetryContext;
import org.springframework.retry.backoff.BackOffContext;
import org.springframework.retry.backoff.BackOffInterruptedException;
import org.springframework.retry.backoff.BackOffPolicy;
import org.springframework.retry.policy.SimpleRetryPolicy;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * 模型调用的默认重试策略。
 *
 * <h2>为什么必须显式接管</h2>
 * classpath 上的 {@code spring-ai-autoconfigure-retry} 提供带 {@code @ConditionalOnMissingBean}
 * 的 {@code RetryTemplate}，缺省为 <b>maxAttempts=10 / 退避 2s×5 上限 3min</b>；对一次摘要请求
 * （父预算 {@code app.ai.context.summary-timeout}=60s）或一轮对话（{@code total-budget}=300s），
 * 这套退避都可能把预算吃穿。本类策略由 {@link AiRetryConfig} 注册成自有 bean，
 * 保证配置面写的策略就是运行态实际使用的策略。
 *
 * <h2>策略</h2>
 * <ol>
 * <li><b>只重试瞬时故障</b>：{@link TransientAiException}（上游 5xx / 429）、
 * {@link ResourceAccessException}（RestClient 网络层）、{@code WebClientRequestException}
 * （spring-webflux 的 WebClient）、{@link IOException} 族。{@code NonTransientAiException}
 * （4xx：鉴权/参数/越窗）<b>不重试</b>。</li>
 * <li><b>指数退避 + 对称抖动</b>：0.5s 起、×2，确定性基数先封顶 5s，再施加 {@code ±25%} 抖动，
 * 故抖动后单次可达 {@code 6250ms}。{@value #MAX_ATTEMPTS} 次尝试（= 2 次重试）的最坏退避总和 =
 * {@value #MAX_TOTAL_BACKOFF_MS}ms，对 60s 的摘要父预算占比 <b>3.2%</b>（上限要求 ≤ 20%，
 * 见 {@link #totalBackoffUpperBoundMs()}）。</li>
 * </ol>
 *
 * <p>Spring Retry 2.0.12 的 {@code ExponentialRandomBackOffPolicy}（2.0.11 与 2.0.12 该类实现一致）：
 * 第 {@code n} 轮先取 {@code min(initialInterval×multiplier^(n-1), maxInterval)} 作为下界，
 * 乘以 {@code [1, multiplier]} 的随机数后再次按 {@code maxInterval} 封顶。以本类参数
 * {@code initialInterval=500 / multiplier=2 / maxInterval=5000} 配置该策略时，各轮区间为
 * {@code [500,1000]}、{@code [1000,2000]}、{@code [2000,4000]}、{@code [4000,5000]}；
 * 第 5 轮起固定 {@code [5000,5000]}。{@code maxInterval} 是单次睡眠上限，该策略不能直接表达
 * 总退避预算；每轮受 {@code maxInterval} 约束，总上界可由调用方按轮数推导。
 *
 * <p>本类差异：第 {@code n} 轮区间为
 * {@code [baseMs(n)×0.75, baseMs(n)×1.25]}，其中 {@code baseMs(n)} 先按 {@code MAX_BACKOFF_MS}
 * 封顶；因此单次睡眠可到 {@code 6250ms}（{@code 5000×1.25}）。{@link #totalBackoffUpperBoundMs()}
 * 只对当前 {@value #MAX_ATTEMPTS} 次尝试（2 次重试，1875ms）给出可断言上界，不是任意轮数的预算。
 * 抖动源可注入以便稳定测试。
 */
@Slf4j
public final class AiRetryDefaults {

    /**
     * 一次模型调用最多 3 次（首轮 + 2 次重试）：再多的重试不如把剩余时间留给上层重试（整轮重来）。
     */
    public static final int MAX_ATTEMPTS = 3;

    /**
     * 首次重试的退避基线（毫秒）。
     */
    public static final long INITIAL_BACKOFF_MS = 500L;

    /**
     * 确定性退避基数的上限（毫秒）；施加 {@code ±25%} 抖动后单次睡眠可超过该值。
     */
    public static final long MAX_BACKOFF_MS = 5_000L;

    /**
     * 退避倍数。
     */
    public static final double MULTIPLIER = 2d;

    /**
     * 抖动幅度（相对基线）：`±25%`。
     */
    public static final double JITTER_RATIO = 0.25d;

    /**
     * {@value #MAX_ATTEMPTS} 次尝试的最坏退避总和（毫秒）= 500×1.25 + 1000×1.25。
     */
    public static final long MAX_TOTAL_BACKOFF_MS = Math.round(
            INITIAL_BACKOFF_MS * (1 + JITTER_RATIO) + Math.min(INITIAL_BACKOFF_MS * MULTIPLIER, MAX_BACKOFF_MS)
                    * (1 + JITTER_RATIO));

    private AiRetryDefaults() {
    }

    /**
     * 生产重试模板：瞬时故障 + 指数抖动退避。
     *
     * <p>抖动源取 {@link ThreadLocalRandom#current()}（按调用线程取，不在构造期固化 —— 单测与生产同一份实现）。
     */
    public static RetryTemplate retryTemplate() {
        return retryTemplate(() -> ThreadLocalRandom.current().nextDouble());
    }

    /**
     * 可注入抖动源的重载（单测给固定样本：0 = −25%，0.5 = 基线，1 = +25%）。
     */
    public static RetryTemplate retryTemplate(DoubleSupplier jitterSample) {
        RetryTemplate template = new RetryTemplate();
        template.setRetryPolicy(new SimpleRetryPolicy(MAX_ATTEMPTS, transientFailures(), true, false));
        template.setBackOffPolicy(new JitteredExponentialBackOff(jitterSample));
        template.setThrowLastExceptionOnExhausted(false);
        return template;
    }

    /**
     * 瞬时故障白名单（`true` = 重试）。`traverseCauses=true` 让包装过的网络异常也能命中。
     *
     * <p>{@code WebClientRequestException} 属于 {@code spring-webflux} 的 {@code WebClient}，
     * 当前 compile classpath 可直接 import；本类仍以类名登记，运行时解析后同样纳入瞬时故障。
     */
    static Map<Class<? extends Throwable>, Boolean> transientFailures() {
        Map<Class<? extends Throwable>, Boolean> map = new HashMap<>();
        map.put(TransientAiException.class, true);
        map.put(ResourceAccessException.class, true);
        map.put(IOException.class, true);
        try {
            @SuppressWarnings("unchecked")
            Class<? extends Throwable> webClientRequest = (Class<? extends Throwable>) Class
                    .forName("org.springframework.web.reactive.function.client.WebClientRequestException");
            map.put(webClientRequest, true);
        } catch (ClassNotFoundException ex) {
            // 反应式客户端不在 classpath：该条豁免可省
            log.warn("WebClientRequestException is not on the classpath; reactive client failures are not retried", ex);
        }
        return map;
    }

    /**
     * 第 {@code retryNo} 次重试（1 = 第一次重试）的退避基线（毫秒）。
     */
    static long baseMs(int retryNo) {
        int n = Math.max(1, retryNo);
        double raw = INITIAL_BACKOFF_MS * Math.pow(MULTIPLIER, n - 1);
        return Math.min((long) Math.round(raw), MAX_BACKOFF_MS);
    }

    /**
     * 最坏退避总和的<b>运行期</b>算式（供"占父预算比例"断言）：上界取 `1+JITTER_RATIO`。
     *
     * @param maxAttempts 尝试次数（≥1）
     */
    public static long totalBackoffUpperBoundMs(int maxAttempts) {
        int retries = Math.max(0, maxAttempts - 1);
        long sum = 0L;
        for (int retryNo = 1; retryNo <= retries; retryNo++) {
            sum += Math.round(baseMs(retryNo) * (1 + JITTER_RATIO));
        }
        return sum;
    }

    /**
     * 生产取值下的最坏退避总和（毫秒）。
     */
    public static long totalBackoffUpperBoundMs() {
        return totalBackoffUpperBoundMs(MAX_ATTEMPTS);
    }

    /**
     * 指数 + 对称抖动的退避实现。
     *
     * <p>{@link BackOffPolicy} 的契约是同步阻塞，故使用 {@link Thread#sleep(long)} 等待；
     * 抖动样本由 {@link DoubleSupplier} 提供，生产取 {@link ThreadLocalRandom}，测试可固定。
     * 与 {@code ExponentialRandomBackOffPolicy} 相比，本实现先封顶确定性基数再对称抖动，抖动后
     * 单次可达 {@code 6250ms}（{@code MAX_BACKOFF_MS×1.25}）。
     */
    static final class JitteredExponentialBackOff implements BackOffPolicy {

        private final DoubleSupplier jitterSample;

        JitteredExponentialBackOff(DoubleSupplier jitterSample) {
            this.jitterSample = jitterSample;
        }

        @Override
        public BackOffContext start(RetryContext context) {
            return new State();
        }

        @Override
        public void backOff(BackOffContext backOffContext) throws BackOffInterruptedException {
            State state = (State) backOffContext;
            state.retryNo++;
            double sample = clamp01(this.jitterSample.getAsDouble());
            long sleep = Math.round(baseMs(state.retryNo) * (1 - JITTER_RATIO + 2 * JITTER_RATIO * sample));
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("model retry backoff interrupted sleepMs={}", sleep, ex);
                throw new BackOffInterruptedException("Model retry backoff interrupted (" + sleep + "ms)", ex);
            }
        }

        static final class State implements BackOffContext {

            private int retryNo;

        }

    }

    private static double clamp01(double sample) {
        if (Double.isNaN(sample)) {
            return 0.5d;
        }
        return Math.max(0d, Math.min(1d, sample));
    }

}
