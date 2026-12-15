package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.observe.LogSampling;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * 索引实例目录（{@code tenant-<id>/instance-<instanceId>}）及其终身排他锁。
 *
 * <p>无锁不得使用目录：首选 instance 目录加锁失败时换新的 incarnation 目录重试；全部失败即失败关闭。
 */
@Slf4j
public final class KbInstanceDirectory implements AutoCloseable {

    private static final String LOCK_FILE = "instance.lock";

    private final Path dir;

    private final FileChannel channel;

    private final FileLock lock;

    private KbInstanceDirectory(Path dir, FileChannel channel, FileLock lock) {
        this.dir = dir;
        this.channel = channel;
        this.lock = lock;
    }

    public Path dir() {
        return this.dir;
    }

    public Path lockFile() {
        return this.dir.resolve(LOCK_FILE);
    }

    public boolean isHeld() {
        return this.lock != null && this.lock.isValid() && this.channel.isOpen();
    }

    /**
     * 取得一个带排他锁的实例目录；冲突/IO失败时更换 incarnation，全部失败返回 {@code null}（调用方必须失败关闭）。
     */
    public static KbInstanceDirectory acquire(Path baseIndexDir, long tenantId, String instanceId) {
        Path tenantDir = baseIndexDir.resolve("tenant-" + tenantId);
        try {
            Files.createDirectories(tenantDir);
        } catch (IOException ex) {
            log.warn("could not create KB tenant index directory dir={}", tenantDir, ex);
            return null;
        }
        String baseName = "instance-" + safeName(instanceId);
        for (int attempt = 0; attempt < 4; attempt++) {
            String name = attempt == 0 ? baseName : baseName + "-" + UUID.randomUUID().toString().substring(0, 8);
            Path candidate = tenantDir.resolve(name);
            KbInstanceDirectory acquired = tryOpen(candidate);
            if (acquired != null) {
                return acquired;
            }
        }
        log.warn("could not acquire an exclusive KB instance directory lock tenantId={} base={}", tenantId, tenantDir);
        return null;
    }

    private static KbInstanceDirectory tryOpen(Path candidate) {
        try {
            Files.createDirectories(candidate);
        } catch (IOException ex) {
            log.warn("could not create KB instance directory dir={}", candidate, ex);
            return null;
        }
        Path lockPath = candidate.resolve(LOCK_FILE);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null || !lock.isValid()) {
                closeQuietly(lock, channel);
                return null;
            }
            return new KbInstanceDirectory(candidate, channel, lock);
        } catch (OverlappingFileLockException | IOException | UnsupportedOperationException ex) {
            if (LogSampling.canAcquire("kb-instance-lock")) {
                log.warn("KB instance directory lock unavailable dir={} (keeping directory untouched)", candidate, ex);
            }
            closeQuietly(null, channel);
            return null;
        }
    }

    private static String safeName(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return "unknown";
        }
        return instanceId.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static FileLock tryLockForCleanup(Path instanceDir, FileChannel[] holder) {
        Path lockPath = instanceDir.resolve(LOCK_FILE);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null || !lock.isValid()) {
                closeQuietly(lock, channel);
                return null;
            }
            holder[0] = channel;
            return lock;
        } catch (OverlappingFileLockException | IOException | UnsupportedOperationException ex) {
            if (LogSampling.canAcquire("kb-ceiling-cleanup-lock")) {
                log.warn("could not acquire KB cleanup lock (directory kept) dir={}", instanceDir, ex);
            }
            closeQuietly(null, channel);
            return null;
        }
    }

    static void closeQuietly(FileLock lock, FileChannel channel) {
        if (lock != null && lock.isValid()) {
            try {
                lock.release();
            } catch (IOException ex) {
                if (LogSampling.canAcquire("kb-instance-lock-close")) {
                    log.warn("could not release KB instance lock", ex);
                }
            }
        }
        if (channel != null && channel.isOpen()) {
            try {
                channel.close();
            } catch (IOException ex) {
                if (LogSampling.canAcquire("kb-instance-lock-close")) {
                    log.warn("could not close KB instance lock channel", ex);
                }
            }
        }
    }

    @Override
    public void close() {
        closeQuietly(this.lock, this.channel);
    }
}
