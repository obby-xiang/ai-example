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
 * 单一绑定，避免同一组键在多处定义。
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
     * 启动期校验 {@code app.task.sse.emitter-timeout} 必须为正。
     *
     * <p>读的是绑定后的值（绑定先于 {@code @PostConstruct}）。{@code 0} 表示订阅者没有生命周期
     * 超时，卡住的写只能等容器连接超时兜底，释放时刻随连接配置漂移，因此非正值直接 fail-fast。
     */
    @PostConstruct
    void verifyTaskSseEmitterTimeout() {
        Task.Sse sse = this.task.getSse();
        if (sse == null) {
            throw new IllegalStateException("app.task.sse must be configured; set app.task.sse.emitter-timeout");
        }
        Duration emitterTimeout = sse.getEmitterTimeout();
        if (emitterTimeout == null || emitterTimeout.isZero() || emitterTimeout.isNegative()) {
            throw new IllegalStateException("app.task.sse.emitter-timeout must be > 0 (current = " + emitterTimeout
                    + "); zero or a negative value disables the subscriber lifetime timeout, leaving blocked writes"
                    + " after the 15s write budget with only the container connection-timeout as a fallback"
                    + " (default 120s, varying with configuration)");
        }
    }

    /**
     * 启动期校验 {@code app.task.sse.write-timeout} 必须为正。
     *
     * <p>非正值会被 {@code SseWriteBudget.on} 静默回落成缺省 15s，使配置面与运行面不一致，
     * 因此与 {@code emitter-timeout} 一样 fail-fast。
     */
    @PostConstruct
    void verifyTaskSseWriteTimeout() {
        Task.Sse sse = this.task.getSse();
        if (sse == null) {
            throw new IllegalStateException("app.task.sse must be configured; set app.task.sse.write-timeout");
        }
        Duration writeTimeout = sse.getWriteTimeout();
        if (writeTimeout == null || writeTimeout.isZero() || writeTimeout.isNegative()) {
            throw new IllegalStateException("app.task.sse.write-timeout must be > 0 (current = " + writeTimeout
                    + "); zero or a negative value silently falls back to SseWriteBudget's default of 15s,"
                    + " making runtime behavior differ from the configuration; use a smaller positive value"
                    + " to release blocked writes sooner");
        }
    }

    /**
     * 启动期校验作业看门狗四键均为正，且 {@code heartbeat-interval × dead-multiplier < max-execution-time}。
     *
     * <p>判死窗必须小于绝对上限，否则作业会先被判超时，dead-multiplier 失去意义；非正值没有降级
     * 解释空间，故 fail-fast。
     */
    @PostConstruct
    void verifyJobWatchdogKeys() {
        Duration heartbeatInterval = this.job.getHeartbeatInterval();
        Job.Watchdog watchdog = this.job.getWatchdog();
        if (watchdog == null) {
            throw new IllegalStateException("app.job.watchdog must be configured; set app.job.watchdog.scan-period"
                    + " and app.job.watchdog.dead-multiplier");
        }
        Duration scanPeriod = watchdog.getScanPeriod();
        int deadMultiplier = watchdog.getDeadMultiplier();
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
            // 溢出守卫：极大家 × dead-multiplier 溢出时统一 fail-fast 面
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

    /**
     * 启动期校验 {@code app.job.batch-size} 与 {@code app.job.demo-batch-delay-ms}。
     *
     * <p>批大小必须为正：作业分片以它为模数推进，0 会抛 {@link ArithmeticException}，负值会破坏
     * 分片边界；演示延迟必须非负：{@link Thread#sleep(long)} 对负值抛 {@link IllegalArgumentException}。
     * 缺省 100/300 不变。
     */
    @PostConstruct
    void verifyJobBatchKeys() {
        if (this.job.getBatchSize() <= 0) {
            throw new IllegalStateException("app.job.batch-size must be > 0 (current = " + this.job.getBatchSize()
                    + "); job runners use it as a modulo divisor for batch boundaries");
        }
        if (this.job.getDemoBatchDelayMs() < 0) {
            throw new IllegalStateException("app.job.demo-batch-delay-ms must be >= 0 (current = "
                    + this.job.getDemoBatchDelayMs() + "); a negative value makes Thread.sleep fail on every batch");
        }
    }

    @Getter
    @Setter
    public static class Job {
        private int demoBatchDelayMs = 300;
        private int batchSize = 100;

        /**
         * 作业心跳间隔（{@code app.job.heartbeat-interval}，缺省 30s）：执行器在每个分片边界续期一次。
         *
         * <p>{@code @DurationUnit(SECONDS)}：裸数字按秒解释，避免无单位覆盖退化成毫秒级误杀；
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
         * 演示节拍（{@code demo-batch-delay-ms}）不计入生产口径。
         *
         * <p>{@code @DurationUnit(SECONDS)}：裸数字按秒解释。
         */
        @DurationUnit(ChronoUnit.SECONDS)
        private Duration maxExecutionTime = Duration.ofMinutes(30);

        @Getter
        @Setter
        public static class Watchdog {
            /**
             * 扫描周期（{@code app.job.watchdog.scan-period}，缺省 10s）：看门狗每周期扫一遍
             * PENDING/RUNNING 作业。判死最坏发现延迟 = 判死窗 + 一个扫描周期。
             *
             * <p>{@code @DurationUnit(SECONDS)}：裸数字按秒解释。
             */
            @DurationUnit(ChronoUnit.SECONDS)
            private Duration scanPeriod = Duration.ofSeconds(10);

            /**
             * 判死倍数（{@code app.job.watchdog.dead-multiplier}，缺省 3）：失联超过
             * {@code heartbeat-interval × dead-multiplier} 判死。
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
         * 任务级 SSE 通道（{@code GET /api/tasks/{id}/events}）的写侧预算。
         *
         * <p>写侧是阻塞式 servlet 写，与 AI 通道取同一缺省 15s
         * （见 {@link com.example.configmgr.common.sse.SseWriteBudget}）。
         */
        @Getter
        @Setter
        public static class Sse {

            /**
             * 单帧写出的超时预算（缺省 15s）。超预算即摘除该订阅者并记 WARN，调用线程按预算脱身。
             *
             * <p>必须 &gt; 0：非正值会被 {@code SseWriteBudget.on} 静默回落成缺省 15s，
             * 故由启动期 {@link AppProperties#verifyTaskSseWriteTimeout()} 拦下。
             */
            private Duration writeTimeout = Duration.ofMillis(SseWriteBudget.DEFAULT_TIMEOUT_MILLIS);

            /**
             * 订阅者（{@code SseEmitter}）的生命周期超时，必须 &gt; 0（{@code 0L} = 永不过期；
             * 启动期由 {@link AppProperties#verifyTaskSseEmitterTimeout()} 强制）。
             *
             * <p>作用不是限制一帧写多久（那是 write-timeout），而是给这条流一个终期：到点容器关闭连接，
             * 阻塞写抛 IOException 后线程退出。它不是写侧唯一的释放手段：卡住的写通常更早被容器连接
             * 写超时收场；{@code 0L} 只是少这一层，释放时刻随连接配置漂移。缺省 5 分钟；
             * 前端 EventSource 断线会自动重连，快照轮询兜底。
             */
            private Duration emitterTimeout = Duration.ofMinutes(5);
        }
    }
}
