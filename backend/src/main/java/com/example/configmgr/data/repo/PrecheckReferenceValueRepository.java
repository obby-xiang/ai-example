package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.PrecheckReferenceValue;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * 本轮预检临时引用值索引的定向查询与 keyset 清理。
 */
public interface PrecheckReferenceValueRepository extends JpaRepository<PrecheckReferenceValue, Long> {

    /**
     * 普通索引前缀 + 完整值精确匹配；不提取 JSON，不建立全任务合法值集合。
     */
    @Query("SELECT DISTINCT r.fieldValue FROM PrecheckReferenceValue r "
            + "WHERE r.jobId = :jobId AND r.defCode = :defCode AND r.fieldCode = :fieldCode "
            + "AND r.sourceType IN :sourceTypes AND r.fieldValue IN :values")
    List<String> findExistingValues(@Param("jobId") Long jobId,
                                    @Param("defCode") String defCode,
                                    @Param("fieldCode") String fieldCode,
                                    @Param("sourceTypes") Collection<String> sourceTypes,
                                    @Param("values") Collection<String> values);

    /**
     * 本作业索引 id keyset 页（清理用）。
     */
    @Query("SELECT r.id FROM PrecheckReferenceValue r WHERE r.jobId = :jobId AND r.id > :afterId "
            + "ORDER BY r.id ASC")
    List<Long> findIdsByJobIdAfter(@Param("jobId") Long jobId, @Param("afterId") Long afterId, Pageable pageable);

    /**
     * 本任务索引 id keyset 页（新预检清理用）。
     */
    @Query("SELECT r.id FROM PrecheckReferenceValue r WHERE r.taskId = :taskId AND r.id > :afterId "
            + "ORDER BY r.id ASC")
    List<Long> findIdsByTaskIdAfter(@Param("taskId") Long taskId, @Param("afterId") Long afterId, Pageable pageable);

    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM PrecheckReferenceValue r WHERE r.id IN :ids")
    int deleteByIds(@Param("ids") Collection<Long> ids);

    /**
     * 其他作业候选页：只投影 id/jobId，避免把 CLOB 值水合进内存。
     */
    @Query("SELECT r.id AS id, r.jobId AS jobId FROM PrecheckReferenceValue r WHERE r.id > :afterId "
            + "ORDER BY r.id ASC")
    List<Candidate> findCandidatesAfterId(@Param("afterId") Long afterId, Pageable pageable);

    long countByJobId(Long jobId);

    long countByTaskId(Long taskId);

    interface Candidate {

        Long getId();

        Long getJobId();
    }
}
