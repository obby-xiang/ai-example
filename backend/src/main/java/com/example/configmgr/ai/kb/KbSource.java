package com.example.configmgr.ai.kb;

import org.apache.commons.lang3.ObjectUtils;

/**
 * 知识源抽象（追加 2）：{@code KbService} 只依赖本接口，生产可切 HTTP 源而不动检索/工具/提示词。
 *
 * <h2>两个实现的契约差异</h2>
 * <ul>
 * <li>{@link LocalDirKbSource}（默认）：目录里 {@code manifest.json} + {@code *.md}；每次刷新按文件
 * 内容<b>实算 sha</b>（已有声明不符则 fail-fast）；{@code etag} 恒 null（不需要整份短路）；</li>
 * <li>{@link HttpKbSource}（生产）：先拉 {@code manifest.json}（带 {@code If-None-Match}），
 * 304 即"整份未变"；按 manifest 的 sha 决定哪些文档要重新拉正文。</li>
 * </ul>
 *
 * <p>失败语义统一为抛 {@link KbSourceException}：<b>由调用方 fail-open</b>（保留旧索引 + WARN），
 * 源本身不清空、不返回空 manifest。
 */
public interface KbSource {

    /**
     * 源类型（诊断面展示：{@code local} / {@code http}）。
     */
    String kind();

    /**
     * 启动前准备（{@code KbService} 在第一次建索引前调用；默认无操作）。
     *
     * <p>local 源据此在知识目录不存在/为空时从 classpath 播种样例（{@link KbSampleSeeder}）；
     * http 源没有本地目录，保持无操作 —— 生产覆盖路径不受影响。
     */
    default void prepare() {
    }

    /**
     * 拉取 manifest。
     *
     * @param previousEtag 上一次成功拉取拿到的 ETag（可空）；HTTP 源据此发 {@code If-None-Match}
     * @return 拉取结果（{@code notModified=true} 表示可复用旧索引）
     */
    ManifestFetch fetchManifest(String previousEtag) throws KbSourceException;

    /**
     * 带"强制回源"语义的重载（默认忽略 force）：只有 {@link CachedKbSource} 需要它跳过刷新节流；
     * 直连源（local/http）本来就是"调用即回源"，无须区分。
     */
    default ManifestFetch fetchManifest(String previousEtag, boolean force) throws KbSourceException {
        return fetchManifest(previousEtag);
    }

    default ManifestFetch fetchManifest(String previousEtag, boolean force, RefreshBudget budget)
            throws KbSourceException {
        budget.check();
        ManifestFetch fetched = fetchManifest(previousEtag, force);
        budget.check();
        return fetched;
    }

    /**
     * 拉取单篇正文（UTF-8 文本）。
     */
    String fetchContent(KbDocMeta meta) throws KbSourceException;

    default String fetchContent(KbDocMeta meta, RefreshBudget budget) throws KbSourceException {
        budget.check();
        String content = fetchContent(meta);
        budget.check();
        return content;
    }

    final class RefreshBudget {
        private final long deadlineNanos;
        private final long budgetNanos;

        private RefreshBudget(java.time.Duration budget) {
            this.budgetNanos = Math.max(1L, budget.toNanos());
            this.deadlineNanos = System.nanoTime() + this.budgetNanos;
        }

        public static RefreshBudget within(java.time.Duration budget) {
            return new RefreshBudget(budget);
        }

        public void check() throws KbSourceException {
            remaining();
        }

        public java.time.Duration remaining() throws KbSourceException {
            long remaining = this.deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                throw new KbSourceException("KB refresh wait exceeded budget " + (this.budgetNanos / 1_000_000L)
                        + "ms; underlying I/O may not be interruptible");
            }
            return java.time.Duration.ofNanos(remaining);
        }

        public boolean expired() {
            return isExpired();
        }

        public boolean isExpired() {
            return this.deadlineNanos - System.nanoTime() <= 0L;
        }
    }

    /**
     * manifest 拉取结果。
     *
     * @param manifest      解析后的 manifest（{@code notModified=true} 时可为 null）
     * @param etag          本次响应的 ETag（可空）
     * @param notModified   304 / 整份未变
     * @param corpusVersion 缓存内内容寻址的不可变语料版本（直连源可空）
     * @param contents      本轮已经读取的正文（按文档 id 索引，避免重复 I/O）
     */
    record ManifestFetch(KbManifest manifest, String etag, boolean notModified, String corpusVersion,
                         java.util.Map<String, String> contents) {

        public ManifestFetch {
            contents = java.util.Map.copyOf(ObjectUtils.getIfNull(contents, java.util.Map.of()));
        }

        public ManifestFetch(KbManifest manifest, String etag, boolean notModified) {
            this(manifest, etag, notModified, null);
        }

        public ManifestFetch(KbManifest manifest, String etag, boolean notModified, String corpusVersion) {
            this(manifest, etag, notModified, corpusVersion, java.util.Map.of());
        }

        public static ManifestFetch modified(KbManifest manifest, String etag) {
            return new ManifestFetch(manifest, etag, false);
        }

        public static ManifestFetch modified(KbManifest manifest, String etag, String corpusVersion) {
            return new ManifestFetch(manifest, etag, false, corpusVersion);
        }

        public static ManifestFetch modified(KbManifest manifest, String etag, String corpusVersion,
                                             java.util.Map<String, String> contents) {
            return new ManifestFetch(manifest, etag, false, corpusVersion, contents);
        }

        public String contentFor(String docId) {
            return this.contents.get(docId);
        }

        public static ManifestFetch notModified(String etag) {
            return new ManifestFetch(null, etag, true);
        }
    }
}
