package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 知识库 manifest（{@code manifest.json}）：一次刷新里"有哪些文档、各自版本是什么"的唯一事实源。
 *
 * <p>HTTP 源用它做增量（按 {@code sha}）与 ETag 短路；local 源用它承载标题/别名/术语等元数据。
 * 解析失败必须抛 {@link KbSourceException}（由 {@code KbService} fail-open：保留旧索引 + WARN），
 * <b>不能</b>当作"空知识库"——那会让一次网络抖动清空线上检索面。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record KbManifest(
        @JsonProperty("version") String version,
        @JsonProperty("generated_at") String generatedAt,
        @JsonProperty("docs") List<KbDocMeta> docs) {

    public KbManifest {
        version = StringUtils.defaultString(version);
        generatedAt = StringUtils.defaultString(generatedAt);
        docs = List.copyOf(ObjectUtils.getIfNull(docs, List.of()));
    }

    /**
     * 解析 manifest 原文；任何结构问题（坏 JSON / 空字节 / docs 为空 / id 重复）都视为源不可用。
     */
    public static KbManifest parse(byte[] json) throws KbSourceException {
        if (ArrayUtils.isEmpty(json)) {
            throw new KbSourceException("manifest.json is missing or empty; expected an object");
        }
        try {
            KbManifest manifest = AiJsonUtils.OBJECT_MAPPER.readValue(json, KbManifest.class);
            if (manifest == null) {
                throw new KbSourceException("manifest.json parsed as null; expected an object");
            }
            return manifest;
        } catch (IOException e) {
            throw new KbSourceException("Failed to parse manifest.json", e);
        }
    }

    /**
     * 校验 manifest 自身的一致性（docs 非空、id 非空且唯一、标题非空）；返回可行动的失败原因。
     */
    public void validate() throws KbSourceException {
        if (CollectionUtils.isEmpty(docs)) {
            // 空清单不是"空知识库"：一次发布/同步故障就会把线上检索面清空，
            // 调用方按源不可用处理（保留旧索引 + WARN），就绪态不得成立。
            throw new KbSourceException("manifest.json contains no documents; treating the source as unavailable and keeping the previous index");
        }
        Set<String> seen = new HashSet<>();
        for (KbDocMeta doc : docs) {
            if (doc == null || StringUtils.isBlank(doc.id())) {
                throw new KbSourceException("manifest.json contains a document entry without an id");
            }
            if (!seen.add(doc.id())) {
                throw new KbSourceException("Duplicate document id in manifest.json: " + doc.id());
            }
            if (StringUtils.isBlank(doc.title())) {
                throw new KbSourceException("Document " + doc.id() + " in manifest.json has no title");
            }
        }
    }
}
