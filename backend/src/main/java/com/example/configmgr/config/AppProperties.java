package com.example.configmgr.config;

import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.common.sse.SseWriteBudget;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.stereotype.Component;
import lombok.Getter;
import lombok.Setter;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

/**
 * 基座业务配置（{@code app.*}）。
 *
 * <p>
 * {@code app.ai.*} 不在本类：AI Runtime 的运行参数由 {@code com.example.configmgr.ai.config.AiProperties}
 * 单一绑定（S4.2-P1 遗留 N4 的"双绑定"已消除 —— 原来的 {@code AppProperties.Ai}
 * 带 max-iterations/session-ttl-minutes/hitl-timeout-minutes/thinking-disabled 四个键，
 * 与规格 §4 的键表重复或已失效，本棒一并删除）。
 */
@Slf4j
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private Job job = new Job();
    private FileStorage file = new FileStorage();
    private Task task = new Task();

    /**
     * 启动期校验 {@code app.task.sse.emitter-timeout} 必须为正（2026-10-10 独立复核 S4-⑨ 收口）。
     *
     * <p>
     * 读的是<b>绑定后</b>的值：{@code ConfigurationPropertiesBindingPostProcessor} 在
     * {@code @PostConstruct} 之前完成绑定，与 {@link com.example.configmgr.ai.config.AiProperties}
     * 的容量联动校验同口径（同一处失败面：属性 bean 自身的初始化）。{@code 0} ⇒ 该订阅者没有生命周期
     * 超时：卡住的写在 15s 写预算之后只剩容器写超时（{@code server.tomcat.connection-timeout}，
     * 缺省 120s，随连接配置漂移）兜底，滞留在连接上的写线程与投递上下文的清理时刻也随之漂移 ——
     * 正是本包要消除的最弱一档。
     *
     * <p>
     * 这里 <b>fail-fast</b>（不是只告警）：与容量联动校验不同，本项配错没有"性能降级"这种解释空间，
     * 它直接废掉"每条流有终期"这一前提。
     */
    @PostConstruct
    void verifyTaskSseEmitterTimeout() {
        Duration emitterTimeout = this.task.getSse().getEmitterTimeout();
        if (emitterTimeout == null || emitterTimeout.isZero() || emitterTimeout.isNegative()) {
            throw new IllegalStateException("app.task.sse.emitter-timeout must be > 0 (current = " + emitterTimeout
                    + "); zero or a negative value disables the subscriber lifetime timeout, leaving blocked writes"
                    + " after the 15s write budget with only the container connection-timeout as a fallback"
                    + " (default 120s, varying with configuration)");
        }
    }

    /**
     * 启动期校验 {@code app.task.sse.write-timeout} 必须为正（2026-10-10 复核 S3-1 收口：守卫对称化）。
     *
     * <p>
     * 与 {@link #verifyTaskSseEmitterTimeout()} 同姿态、同失败面：{@code SseWriteBudget.on} 对
     * <b>非正</b>预算会<b>静默回落</b>缺省 15s（{@code timeoutMillis > 0 ? timeoutMillis : DEFAULT}）。
     * 于是运维显式配 {@code write-timeout: 0s}（意图"取消写预算"）、或负值/笔误，
     * <b>没有任何告警</b>就把运行行为挪到了 15s —— 配置文件与运行行为不符，排障时误导；
     * 而同一个属性 bean 里的 {@code emitter-timeout} 却 fail-fast，是同一处两种守卫姿态。
     *
     * <p>
     * 读的同样是<b>绑定后</b>的值，且与 AI 通道（{@link com.example.configmgr.ai.config.AiProperties}
     * 上的 write-timeout 守卫）同款校验、对称覆盖，两条 SSE 通道一道收口。这里也<b>fail-fast</b>
     * （不是只告警）：0/负值没有"性能降级"这种解释空间，它只会让配置面与运行面说两套话。
     */
    @PostConstruct
    void verifyTaskSseWriteTimeout() {
        Duration writeTimeout = this.task.getSse().getWriteTimeout();
        if (writeTimeout == null || writeTimeout.isZero() || writeTimeout.isNegative()) {
            throw new IllegalStateException("app.task.sse.write-timeout must be > 0 (current = " + writeTimeout
                    + "); zero or a negative value silently falls back to SseWriteBudget's default of 15s,"
                    + " making runtime behavior differ from the configuration; use a smaller positive value"
                    + " to release blocked writes sooner");
        }
    }

    /**
     * 启动期校验作业看门狗四键（R-96 批 B，Q3/Q4 裁决）：{@code app.job.heartbeat-interval} /
     * {@code app.job.watchdog.scan-period} / {@code app.job.watchdog.dead-multiplier} /
     * {@code app.job.max-execution-time} 必须<b>均为正</b>，且满足上限关系
     * {@code heartbeat-interval × dead-multiplier < max-execution-time}
     * （判死窗必须显著小于绝对上限，否则所有作业都会在"心跳失联"之前先被判超时，
     * dead-multiplier 形同虚设）。
     *
     * <p>
     * 与 {@link #verifyTaskSseEmitterTimeout()} 同姿态、同失败面：{@code ConfigurationProperties}
     * 绑定先于 {@code @PostConstruct}，读的是绑定后的值；0/负值没有"性能降级"的解释空间 ——
     * 心跳间隔为 0 等于"每个分片边界都失联"，绝对上限为 0 等于"一切作业立刻判超时" ——
     * 故<b>fail-fast</b>（{@link IllegalStateException}），不让配置面与运行面说两套话。
     */
    @PostConstruct
    void verifyJobWatchdogKeys() {
        Duration heartbeatInterval = this.job.getHeartbeatInterval();
        Duration scanPeriod = this.job.getWatchdog().getScanPeriod();
        int deadMultiplier = this.job.getWatchdog().getDeadMultiplier();
        Duration maxExecutionTime = this.job.getMaxExecutionTime();
        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new IllegalStateException("app.job.heartbeat-interval must be > 0 (current = " + heartbeatInterval
                    + "); a non-positive value lets the watchdog declare jobs dead at the first batch boundary");
        }
        if (scanPeriod == null || scanPeriod.isZero() || scanPeriod.isNegative()) {
            throw new IllegalStateException("app.job.watchdog.scan-period must be > 0 (current = " + scanPeriod
                    + "); a non-positive value disables watchdog scans and leaves lost jobs without recovery");
        }
        if (deadMultiplier <= 0) {
            throw new IllegalStateException("app.job.watchdog.dead-multiplier must be > 0 (current = " + deadMultiplier
                    + "); a non-positive value declares jobs dead after any heartbeat interval, killing healthy jobs");
        }
        if (maxExecutionTime == null || maxExecutionTime.isZero() || maxExecutionTime.isNegative()) {
            throw new IllegalStateException("app.job.max-execution-time must be > 0 (current = " + maxExecutionTime
                    + "); a non-positive value times out every job immediately and makes job execution unavailable");
        }
        Duration deadWindow;
        try {
            deadWindow = heartbeatInterval.multipliedBy(deadMultiplier);
        } catch (ArithmeticException ex) {
            // 溢出守卫（收口修，红队 m6）：极大家 × dead-multiplier 溢出时统一 fail-fast 面
            // （IllegalStateException 含当前值回显），不让裸 ArithmeticException 逃出启动校验
            LogThrottler.warn(log, "AppProperties.watchdogOverflow", "Job watchdog Duration multiplication overflowed", ex);
            throw new IllegalStateException("app.job watchdog configuration overflows Duration: heartbeat-interval("
                    + heartbeatInterval + ") × dead-multiplier(" + deadMultiplier + "); reduce"
                    + " app.job.heartbeat-interval or app.job.watchdog.dead-multiplier", ex);
        }
        if (deadWindow.compareTo(maxExecutionTime) >= 0) {
            throw new IllegalStateException("Invalid app.job watchdog limit: heartbeat-interval(" + heartbeatInterval
                    + ") × dead-multiplier(" + deadMultiplier + ") = " + deadWindow
                    + " must be < max-execution-time(" + maxExecutionTime + "); the dead-detection window must be"
                    + " significantly shorter than the absolute limit or dead-multiplier has no effect");
        }
    }

    @Getter
    @Setter
    public static class Job {
        private int demoBatchDelayMs = 300;
        private int batchSize = 100;

        /**
         * 作业心跳间隔（{@code app.job.heartbeat-interval}，缺省 30s）：作业执行器在
         * {@link com.example.configmgr.job.service.JobProgressService} 的每个分片边界续期一次。
         * 取值依据 = 业界依据 §12「心跳 30–60s」下沿（K8s 缺省 periodSeconds 10s × failureThreshold 3
         * ≈ 30s 同量级；裁决 Q4 取 30s，判死窗 90s）。
         *
         * <p>{@code @DurationUnit(SECONDS)}（收口修，红队 m3）：裸数字按<b>秒</b>解释
         * （{@code heartbeat-interval: 30} = 30s），不带后缀的运维覆盖不会退化成毫秒级误杀；
         * 带后缀写法（{@code 30s} / {@code 500ms}）行为不变。
         */
        @DurationUnit(ChronoUnit.SECONDS)
        private Duration heartbeatInterval = Duration.ofSeconds(30);

        /**
         * 看门狗配置（{@code app.job.watchdog.*}）；判死最坏发现延迟 = 阈值 + 一个扫描周期。
         */
        private Watchdog watchdog = new Watchdog();

        /**
         * 作业绝对上限（{@code app.job.max-execution-time}，缺省 30m）：到点即判超时 FAILED。
         * 取值依据 = Hangfire {@code InvisibilityTimeout} 官方缺省 30min、业界依据 §12 推荐 30–60min
         * 下沿（裁决 Q3）；{@code demo-batch-delay-ms} 装饰节拍不计入（生产口径）。
         *
         * <p>{@code @DurationUnit(SECONDS)}（收口修，红队 m3）：裸数字按<b>秒</b>解释。
         */
        @DurationUnit(ChronoUnit.SECONDS)
        private Duration maxExecutionTime = Duration.ofMinutes(30);

        @Getter
        @Setter
        public static class Watchdog {
            /**
             * 扫描周期（{@code app.job.watchdog.scan-period}，缺省 10s）：看门狗每周期扫一遍
             * PENDING/RUNNING 作业。判死窗 90s 需可被 E2E/前端在秒级观测（业界依据 §12 的
             * 「1 分钟扫表」对本项目极小表规模偏保守；E2E {@code Wait-Job} 窗口 120s =
             * 90s + 10s + 20s 余量由此派生）。
             *
             * <p>{@code @DurationUnit(SECONDS)}（收口修，红队 m3）：裸数字按<b>秒</b>解释。
             */
            @DurationUnit(ChronoUnit.SECONDS)
            private Duration scanPeriod = Duration.ofSeconds(10);

            /**
             * 判死倍数（{@code app.job.watchdog.dead-multiplier}，缺省 3）：失联超过
             * {@code heartbeat-interval × dead-multiplier} 判死。取值依据 = K8s
             * {@code failureThreshold} 缺省 3 / TIBCO「约 3.5×心跳」（业界依据 §12；裁决 Q4）。
             */
            private int deadMultiplier = 3;
        }
    }

    @Getter
    @Setter
    public static class FileStorage {
        private String storagePath = "./data/files";

        /**
         * 显式多实例开关（{@code app.file.multi-instance}，默认 false）。
         *
         * <p>置 true 时，无论是否激活多实例 profile，都要求 {@link #storagePath} 为绝对路径
         * （否则各实例按自己的 JVM 工作目录解析同一个相对键 → A 写 B 读不到）。
         * 默认 false：单实例本地开发继续允许相对路径，行为不变。
         *
         * <p>多实例 profile（{@code cluster} / {@code multi-instance} / {@code h2tcp} /
         * {@code postgresql}）即使不配置本键，也会被
         * {@link com.example.configmgr.file.FileStorageMultiInstanceGuard} 视为多实例部署。
         */
        private boolean multiInstance = false;
    }

    /**
     * 任务域配置（{@code app.task.*}）。
     */
    @Getter
    @Setter
    public static class Task {

        private Sse sse = new Sse();

        /**
         * 任务级 SSE 通道（{@code GET /api/tasks/{id}/events}）的写侧预算（包②：SSE 写侧超时预算）。
         *
         * <p>
         * 与 AI 通道（{@code app.ai.sse.write-timeout}）取同一缺省 —— 两条通道的写侧是同一形态的
         * 阻塞式 servlet 写，预算口径必须一致（判据与实测见
         * {@link com.example.configmgr.common.sse.SseWriteBudget}）。
         */
        @Getter
        @Setter
        public static class Sse {

            /**
             * 单帧写出的超时预算（缺省 15s）。超预算即摘除该订阅者并记 WARN，
             * 调用线程（作业线程 / 取消接口的 HTTP 线程）按预算脱身。
             *
             * <p>
             * <b>必须 &gt; 0</b>：非正值会被 {@code SseWriteBudget.on} 静默回落成缺省 15s，
             * 故改由启动期 {@link AppProperties#verifyTaskSseWriteTimeout()} 拦下（与
             * {@code emitter-timeout} 同一 fail-fast 姿态）。
             */
            private Duration writeTimeout = Duration.ofMillis(SseWriteBudget.DEFAULT_TIMEOUT_MILLIS);

            /**
             * 订阅者（{@code SseEmitter}）的<b>生命周期</b>超时，必须 &gt; 0（原为 {@code 0L} = 永不过期；
             * 启动期由 {@link AppProperties#verifyTaskSseEmitterTimeout()} 强制）。
             *
             * <p>
             * 作用不是"限制一帧写多久"（那是 write-timeout），而是给这条流一个<b>终期</b>：到点容器关闭
             * 连接 ⇒ 阻塞写抛 IOException ⇒ 线程退出。注意它<b>不是</b>写侧唯一的释放手段 —— 本配置下
             * 卡住的写通常更早被容器的 120s 写超时（{@code server.tomcat.connection-timeout} 派生）以
             * {@code SocketTimeoutException} 收场；{@code 0L} 的语义因此是"少这一层、释放时刻随连接配置
             * 漂移"，而<b>不是</b>"连接永无释放手段"。取值 5 分钟是任务通道自己的流寿命口径
             * （AI 通道自 P1 收口起<b>不设</b>传输层死线：{@code new SseEmitter(-1L)}，因为确认门/表单
             * 等人没有上限；它的机器预算由 {@code StreamWatchdog} 判，与传输层无关 —— 两条通道
             * 不再对齐同一个 emitter 生命周期）。
             *
             * <p>
             * 前端代价已论证可接受：{@code openTaskEvents} 用 {@code EventSource}（断线按 retry 自动
             * 重连），{@code utils/job-watch.ts} 另有固定间隔的快照轮询兜底（"EventSource 断线/代理抖动时
             * 业务不能停在假进度上"）—— 周期性重连不丢业务状态。
             */
            private Duration emitterTimeout = Duration.ofMinutes(5);
        }
    }
}
