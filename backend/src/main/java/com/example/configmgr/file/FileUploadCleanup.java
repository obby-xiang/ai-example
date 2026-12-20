package com.example.configmgr.file;

import com.example.configmgr.task.repo.TaskFileRepository;
import com.google.common.util.concurrent.MoreExecutors;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 未消费上传的共享单飞清理：每实例在 Redis SET NX PX 共享锁下执行有界到期清理与物理孤儿对账，
 * 未获锁直接跳过；启动时立即执行一次有界清理后再注册固定周期；释放使用 owner 令牌 compare-delete
 * Lua，锁 TTL 覆盖单批且实例崩溃后自动过期恢复。
 */
@Slf4j
@Component
public class FileUploadCleanup {

    static final String LOCK_KEY = "file:upload:{upload}:cleanup-lock";

    static final Duration LOCK_TTL = Duration.ofMinutes(5);

    private static final long INTERVAL_SECONDS = 300L;

    private static final int ORPHAN_BATCH_FILES = 100;

    private static final Duration SHUTDOWN_BUDGET = Duration.ofSeconds(2);

    private static final RedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final FileUploadMetadataStore metadataStore;

    private final FileStorageService fileStorage;

    private final TaskFileRepository taskFileRepository;

    private final StringRedisTemplate redis;

    private final ScheduledExecutorService scheduler;

    private volatile ScheduledFuture<?> task;

    public FileUploadCleanup(FileUploadMetadataStore metadataStore, FileStorageService fileStorage,
                             TaskFileRepository taskFileRepository, StringRedisTemplate redis) {
        this.metadataStore = metadataStore;
        this.fileStorage = fileStorage;
        this.taskFileRepository = taskFileRepository;
        this.redis = redis;
        CustomizableThreadFactory threads = new CustomizableThreadFactory("file-upload-cleanup");
        threads.setDaemon(true);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(threads);
    }

    /**
     * 启动立即做一次有界清理（共享锁下），随后按固定周期调度（无初始延迟）。
     */
    @PostConstruct
    public void start() {
        cleanupOnceIfLeader();
        this.task = this.scheduler.scheduleWithFixedDelay(this::cleanupOnceIfLeader, INTERVAL_SECONDS,
                INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * 共享单飞的一次清理：未获得 Redis 锁直接跳过；获得后执行有界到期清理与有界物理孤儿对账，
     * finally 按 owner 令牌 compare-delete 释放。
     *
     * @return {@code true} = 本实例本次实际执行了清理；{@code false} = 未获锁或执行异常
     */
    boolean cleanupOnceIfLeader() {
        String token = UUID.randomUUID().toString();
        Boolean acquired;
        try {
            acquired = this.redis.opsForValue().setIfAbsent(LOCK_KEY, token, LOCK_TTL);
        } catch (RuntimeException ex) {
            log.warn("Upload cleanup lock acquisition failed; skipping this run", ex);
            return false;
        }
        if (!Boolean.TRUE.equals(acquired)) {
            log.debug("Upload cleanup lock held by another instance; skipping this run");
            return false;
        }
        try {
            int expired = this.metadataStore.cleanupExpired(this.fileStorage,
                    key -> this.taskFileRepository.existsByStoragePath(key));
            int orphans = this.metadataStore.reconcileOrphans(this.fileStorage,
                    key -> this.taskFileRepository.existsByStoragePath(key), ORPHAN_BATCH_FILES);
            if (expired > 0 || orphans > 0) {
                log.info("Upload cleanup removed expired={} orphans={}", expired, orphans);
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("Upload cleanup failed; next run will retry", ex);
            return false;
        } finally {
            releaseLock(token);
        }
    }

    private void releaseLock(String token) {
        try {
            this.redis.execute(RELEASE_LOCK_SCRIPT, List.of(LOCK_KEY), token);
        } catch (RuntimeException ex) {
            log.warn("Upload cleanup lock release failed (lock will expire by TTL)", ex);
        }
    }

    @PreDestroy
    public void stop() {
        ScheduledFuture<?> current = this.task;
        if (current != null) {
            current.cancel(false);
        }
        boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.scheduler,
                SHUTDOWN_BUDGET.toMillis(), TimeUnit.MILLISECONDS);
        if (!terminated) {
            log.warn("Upload cleanup scheduler did not terminate within shutdown budget");
        }
    }
}
