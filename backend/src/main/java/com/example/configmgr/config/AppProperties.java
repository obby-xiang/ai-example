package com.example.configmgr.config;

import com.example.configmgr.task.entity.Reviewer;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.stereotype.Component;
import lombok.Getter;
import lombok.Setter;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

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
    private Review review = new Review();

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
            log.warn("Job watchdog Duration multiplication overflowed", ex);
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

    @Getter
    @Setter
    public static class Review {
        private List<Reviewer> reviewers = new ArrayList<>();
    }

}
