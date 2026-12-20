package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.PrecheckReferenceValue;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 引用完整性校验的定向存在性查询：只查询本轮 {@code job_id + def_code + field_code}
 * 临时索引的完整值，不扫描正式/暂存 JSON 表，不建立全任务合法值集合；
 * 查询失败记录 WARN 并抛出包装异常，使预检失败，不伪装为引用值不存在。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class ReferenceValueRepository {

    private final PrecheckReferenceValueRepository indexRepository;

    /**
     * @param includeStaged 是否同时查询本轮暂存索引（IMPORT 暂存路径为 true；非暂存路径只查 PUBLISHED）
     * @param jobId         本轮预检作业 id
     */
    public Set<String> findExisting(boolean includeStaged, Long jobId, String refDefCode,
                                    String refFieldCode, Collection<String> values) {
        List<String> candidates = distinctNonBlank(values);
        if (CollectionUtils.isEmpty(candidates) || jobId == null) {
            return Set.of();
        }
        List<String> sourceTypes = includeStaged
                ? List.of(PrecheckReferenceValue.SOURCE_PUBLISHED, PrecheckReferenceValue.SOURCE_STAGED)
                : List.of(PrecheckReferenceValue.SOURCE_PUBLISHED);
        try {
            List<String> existing = this.indexRepository.findExistingValues(
                    jobId, refDefCode, refFieldCode, sourceTypes, candidates);
            return CollectionUtils.isEmpty(existing) ? Set.of() : new LinkedHashSet<>(existing);
        } catch (Exception e) {
            log.warn("Reference index query failed jobId={} refDef={} field={}",
                    jobId, refDefCode, refFieldCode, e);
            throw new IllegalStateException("Reference index query failed jobId=" + jobId
                    + " refDef=" + refDefCode + " field=" + refFieldCode, e);
        }
    }

    private static List<String> distinctNonBlank(Collection<String> values) {
        if (CollectionUtils.isEmpty(values)) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                result.add(value);
            }
        }
        return result.isEmpty() ? List.of() : new ArrayList<>(result);
    }
}
