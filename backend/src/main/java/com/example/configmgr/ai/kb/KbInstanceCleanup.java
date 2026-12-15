package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.observe.LogSampling;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.Strings;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/**
 * KB 崩溃/滚动遗留 instance 目录的有界回收（每拍最多 100 个 instance 目录，目录名游标回绕）。
 *
 * <p>只有取得 {@code instance.lock} 排他锁才证明原持有者已释放/崩溃；锁获取失败、IO 失败、
 * 文件系统不支持锁一律保留，不做无锁删除。清理只删除 {@code build-*} 内容，保留
 * {@code instance.lock} 与空实例目录供后续安全复用，不在释放锁后删除锁文件或目录。
 */
@Slf4j
public final class KbInstanceCleanup {

    static final int MAX_INSTANCES_PER_SWEEP = 100;

    private static final String LOCK_FILE = "instance.lock";

    private static final String BUILD_PREFIX = "build-";

    private String cursor = "";

    public record SweepResult(int examined, int deleted, boolean more, String nextCursor) {
    }

    private record CandidateBatch(List<String> candidates, boolean more, boolean scanIncomplete) {

        static CandidateBatch incomplete() {
            return new CandidateBatch(List.of(), true, true);
        }
    }

    public String cursor() {
        return this.cursor;
    }

    public synchronized SweepResult sweep(Path indexRoot, KbSource.RefreshBudget budget) {
        if (indexRoot == null || !Files.isDirectory(indexRoot)) {
            return new SweepResult(0, 0, false, this.cursor);
        }
        CandidateBatch batch = collectCandidates(indexRoot, this.cursor, MAX_INSTANCES_PER_SWEEP, budget);
        if (batch.scanIncomplete()) {
            return new SweepResult(0, 0, true, this.cursor);
        }
        if (batch.candidates().isEmpty()) {
            this.cursor = "";
            return new SweepResult(0, 0, false, "");
        }
        int examined = 0;
        int deleted = 0;
        boolean stoppedByBudget = false;
        String lastProcessed = this.cursor;
        for (String relative : batch.candidates()) {
            if (isBudgetExpired(budget)) {
                stoppedByBudget = true;
                break;
            }
            examined++;
            if (cleanupOne(indexRoot.resolve(relative), budget)) {
                deleted++;
            }
            lastProcessed = relative;
            if (isBudgetExpired(budget)) {
                stoppedByBudget = true;
                break;
            }
        }
        boolean more = stoppedByBudget || batch.more();
        this.cursor = more ? lastProcessed : "";
        return new SweepResult(examined, deleted, more, this.cursor);
    }

    private static CandidateBatch collectCandidates(Path indexRoot, String cursor, int limit,
                                                    KbSource.RefreshBudget budget) {
        TreeSet<String> after = new TreeSet<>();
        TreeSet<String> head = new TreeSet<>();
        boolean afterTruncated = false;
        boolean headTruncated = false;
        String safeCursor = cursor == null ? "" : cursor;
        try (DirectoryStream<Path> tenants = Files.newDirectoryStream(indexRoot)) {
            for (Path tenantDir : tenants) {
                if (isBudgetExpired(budget)) {
                    return CandidateBatch.incomplete();
                }
                String tenantName = tenantDir.getFileName().toString();
                if (!Strings.CS.startsWith(tenantName, "tenant-") || !Files.isDirectory(tenantDir)) {
                    continue;
                }
                try (DirectoryStream<Path> instances = Files.newDirectoryStream(tenantDir)) {
                    for (Path instanceDir : instances) {
                        CandidateBatch truncated = collectInstanceCandidate(tenantName, instanceDir,
                                safeCursor, budget, after, head);
                        if (truncated != null) {
                            return truncated;
                        }
                        afterTruncated = afterTruncated || after.size() > limit;
                        if (after.size() > limit) {
                            after.pollLast();
                        }
                        headTruncated = headTruncated || head.size() > limit;
                        if (head.size() > limit) {
                            head.pollLast();
                        }
                    }
                } catch (IOException ex) {
                    if (LogSampling.canAcquire("kb-instance-cleanup-list")) {
                        log.warn("could not list KB tenant instance directories tenantDir={} (kept)", tenantDir, ex);
                    }
                }
            }
        } catch (IOException ex) {
            if (LogSampling.canAcquire("kb-instance-cleanup-list")) {
                log.warn("could not list KB tenant index directories indexRoot={} (kept)", indexRoot, ex);
            }
            return CandidateBatch.incomplete();
        }
        return selectBatch(after, head, limit, afterTruncated, headTruncated);
    }

    private static CandidateBatch collectInstanceCandidate(String tenantName, Path instanceDir,
                                                           String safeCursor, KbSource.RefreshBudget budget,
                                                           TreeSet<String> after, TreeSet<String> head) {
        if (isBudgetExpired(budget)) {
            return CandidateBatch.incomplete();
        }
        String name = instanceDir.getFileName().toString();
        if (!Strings.CS.startsWith(name, "instance-") || !Files.isDirectory(instanceDir)) {
            return null;
        }
        if (!hasBuildContent(instanceDir, budget)) {
            return isBudgetExpired(budget) ? CandidateBatch.incomplete() : null;
        }
        if (isBudgetExpired(budget)) {
            return CandidateBatch.incomplete();
        }
        String relative = tenantName + "/" + name;
        if (relative.compareTo(safeCursor) > 0) {
            after.add(relative);
        } else {
            head.add(relative);
        }
        return null;
    }

    private static CandidateBatch selectBatch(TreeSet<String> after, TreeSet<String> head, int limit,
                                              boolean afterTruncated, boolean headTruncated) {
        List<String> selected = new ArrayList<>(Math.min(limit, after.size() + head.size()));
        selected.addAll(after);
        boolean more = afterTruncated;
        if (!afterTruncated && selected.size() < limit) {
            int remaining = limit - selected.size();
            int taken = 0;
            for (String relative : head) {
                if (taken >= remaining) {
                    break;
                }
                selected.add(relative);
                taken++;
            }
            if (taken < head.size() || headTruncated) {
                more = true;
            }
        } else if (!afterTruncated && selected.size() >= limit && !head.isEmpty()) {
            more = true;
        }
        return new CandidateBatch(selected, more, false);
    }

    private static boolean hasBuildContent(Path instanceDir, KbSource.RefreshBudget budget) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(instanceDir)) {
            for (Path child : children) {
                if (isBudgetExpired(budget)) {
                    return false;
                }
                if (Strings.CS.startsWith(child.getFileName().toString(), BUILD_PREFIX)) {
                    return true;
                }
            }
        } catch (IOException ex) {
            if (LogSampling.canAcquire("kb-instance-cleanup-list")) {
                log.warn("could not inspect KB instance directory during cleanup (kept) dir={}", instanceDir, ex);
            }
        }
        return false;
    }

    private static boolean isBudgetExpired(KbSource.RefreshBudget budget) {
        return budget != null && budget.expired();
    }

    private static boolean cleanupOne(Path instanceDir, KbSource.RefreshBudget budget) {
        if (isBudgetExpired(budget)) {
            return false;
        }
        FileChannel[] channel = new FileChannel[1];
        FileLock lock = KbInstanceDirectory.tryLockForCleanup(instanceDir, channel);
        if (lock == null) {
            return false;
        }
        boolean hadBuild = false;
        boolean allRemoved = true;
        try {
            if (!lock.isValid() || !channel[0].isOpen()) {
                return false;
            }
            try (DirectoryStream<Path> children = Files.newDirectoryStream(instanceDir)) {
                for (Path child : children) {
                    String name = child.getFileName().toString();
                    if (LOCK_FILE.equals(name) || !Strings.CS.startsWith(name, BUILD_PREFIX)) {
                        continue;
                    }
                    if (isBudgetExpired(budget)) {
                        allRemoved = false;
                        break;
                    }
                    hadBuild = true;
                    if (!deleteBounded(child, budget)) {
                        allRemoved = false;
                        break;
                    }
                }
            } catch (IOException ex) {
                if (LogSampling.canAcquire("kb-instance-cleanup-list")) {
                    log.warn("could not list KB instance directory during cleanup (kept) dir={}", instanceDir, ex);
                }
                return false;
            }
        } finally {
            KbInstanceDirectory.closeQuietly(lock, channel[0]);
        }
        return hadBuild && allRemoved;
    }

    static boolean deleteBounded(Path path, KbSource.RefreshBudget budget) {
        return deleteBounded(path, budget == null ? () -> false : budget::expired);
    }

    static boolean deleteBounded(Path path, BooleanSupplier expired) {
        if (expired.getAsBoolean()) {
            return false;
        }
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                    for (Path child : children) {
                        if (!deleteBounded(child, expired)) {
                            return false;
                        }
                    }
                }
                if (expired.getAsBoolean()) {
                    return false;
                }
                return Files.deleteIfExists(path);
            }
            return Files.deleteIfExists(path);
        } catch (IOException ex) {
            // 回收失败一律保留目录，下一轮游标回绕重试。
            if (LogSampling.canAcquire("kb-instance-cleanup-delete")) {
                log.warn("could not delete KB instance build content (kept for retry) path={}", path, ex);
            }
            return false;
        }
    }
}
