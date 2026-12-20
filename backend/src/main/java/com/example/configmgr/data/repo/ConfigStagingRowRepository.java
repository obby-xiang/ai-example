package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.ConfigStagingRow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 暂存行仓储。
 *
 * <p>{@link Modifying} 删除方法不自行开启事务，调用方必须处于写事务中：
 * {@code PrecheckJobRunner#run}、{@code TaskService#delete}、{@code DefinitionService#delete}
 * 均带 {@code @Transactional}。
 */
public interface ConfigStagingRowRepository extends JpaRepository<ConfigStagingRow, Long> {
    List<ConfigStagingRow> findByTaskId(Long taskId);

    /**
     * 按稳定 id 分页消费暂存行（keyset：id > afterId），避免状态更新期间 offset 跳行。
     */
    List<ConfigStagingRow> findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
            Long taskId, String defCode, Long afterId, Pageable pageable);

    /**
     * 行明细稳定分页（按 id 升序）。
     */
    Page<ConfigStagingRow> findByTaskIdAndDefCodeOrderByIdAsc(Long taskId, String defCode, Pageable pageable);

    /**
     * 定向查同一业务键首次写入的暂存行（流式重复主键检测，不建全任务 keyIndex）。
     */
    Optional<ConfigStagingRow> findFirstByTaskIdAndDefCodeAndRowKeyOrderByIdAsc(
            Long taskId, String defCode, String rowKey);

    @Query("SELECT DISTINCT r.defCode FROM ConfigStagingRow r WHERE r.taskId = :taskId")
    List<String> findDistinctDefCodesByTaskId(@Param("taskId") Long taskId);

    @Query(value = "SELECT DISTINCT r.scopeKey FROM ConfigStagingRow r "
            + "WHERE r.taskId = :taskId AND r.defCode = :defCode ORDER BY r.scopeKey",
            countQuery = "SELECT COUNT(DISTINCT r.scopeKey) FROM ConfigStagingRow r "
                    + "WHERE r.taskId = :taskId AND r.defCode = :defCode")
    Page<String> findDistinctScopeKeysPaged(@Param("taskId") Long taskId,
                                            @Param("defCode") String defCode,
                                            Pageable pageable);

    @Query("SELECT MIN(r.createdAt) FROM ConfigStagingRow r "
            + "WHERE r.taskId = :taskId AND r.defCode = :defCode")
    Optional<LocalDateTime> findMinCreatedAt(@Param("taskId") Long taskId, @Param("defCode") String defCode);

    long countByTaskIdAndDefCode(Long taskId, String defCode);

    long countByTaskId(Long taskId);

    @Modifying
    @Query("DELETE FROM ConfigStagingRow r WHERE r.taskId = :taskId")
    void deleteByTaskId(@Param("taskId") Long taskId);

    /**
     * 定义级清理：该配置的全部暂存行（删除定义时的级联范围）。
     */
    long countByDefCode(String defCode);

    @Modifying
    @Query("DELETE FROM ConfigStagingRow r WHERE r.defCode = :defCode")
    void deleteByDefCode(@Param("defCode") String defCode);
}
