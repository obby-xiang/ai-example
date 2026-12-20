package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.ConfigDataRow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ConfigDataRowRepository extends JpaRepository<ConfigDataRow, Long> {

    /**
     * 注意：scope_key 在 GLOBAL 级为 NULL，派生查询的 "=" 无法匹配 NULL。
     * 单行查询使用下面的 null-safe JPQL；批量查询按非空 IN 与 IsNull 分开。
     */
    @Query("SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
            + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey) "
            + "AND r.rowKey = :rowKey")
    Optional<ConfigDataRow> findRow(@Param("defCode") String defCode,
                                    @Param("scopeType") String scopeType,
                                    @Param("scopeKey") String scopeKey,
                                    @Param("rowKey") String rowKey);

    /**
     * 批量读取一批定义在指定 scopeType 与非空 scopeKey 集合下的行。
     */
    List<ConfigDataRow> findByDefCodeInAndScopeTypeInAndScopeKeyIn(
            Collection<String> defCodes, Collection<String> scopeTypes, Collection<String> scopeKeys);

    /**
     * 批量读取一批定义在指定 scopeType 且 scopeKey 为 NULL（GLOBAL）的行。
     */
    List<ConfigDataRow> findByDefCodeInAndScopeTypeInAndScopeKeyIsNull(
            Collection<String> defCodes, Collection<String> scopeTypes);

    @Query(value = "SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
            + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey) "
            + "ORDER BY r.rowKey",
            countQuery = "SELECT COUNT(r) FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
                    + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey)")
    Page<ConfigDataRow> findRowsInScopePaged(@Param("defCode") String defCode,
                                             @Param("scopeType") String scopeType,
                                             @Param("scopeKey") String scopeKey,
                                             Pageable pageable);

    List<ConfigDataRow> findByDefCodeOrderByRowKey(String defCode);

    /**
     * 正式行 id keyset 页：本轮引用索引按引用目标配置项每 pair 最多顺序读取一次。
     */
    @Query("SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.id > :afterId ORDER BY r.id")
    List<ConfigDataRow> findByDefCodeAndIdGreaterThanOrderByIdAsc(@Param("defCode") String defCode,
                                                                  @Param("afterId") Long afterId,
                                                                  Pageable pageable);

    /**
     * REPLACE 并发保护候选：指定范围内、未出现在本轮暂存中、且在暂存之后被修改的已发布行。
     * 按 id keyset 分页，调用方逐页消费而不构造全量正式范围 List。
     */
    @Query("SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
            + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey) "
            + "AND r.updatedAt IS NOT NULL AND r.updatedAt >= :importedAt "
            + "AND NOT EXISTS (SELECT 1 FROM ConfigStagingRow s WHERE s.taskId = :taskId "
            + "AND s.defCode = r.defCode AND s.scopeType = r.scopeType "
            + "AND ((s.scopeKey IS NULL AND r.scopeKey IS NULL) OR s.scopeKey = r.scopeKey) "
            + "AND s.rowKey = r.rowKey) "
            + "AND r.id > :afterId ORDER BY r.id")
    List<ConfigDataRow> findProtectedRowsAfterId(@Param("defCode") String defCode,
                                                 @Param("scopeType") String scopeType,
                                                 @Param("scopeKey") String scopeKey,
                                                 @Param("taskId") Long taskId,
                                                 @Param("importedAt") LocalDateTime importedAt,
                                                 @Param("afterId") Long afterId,
                                                 Pageable pageable);

    /**
     * REPLACE 差集删除：范围内未出现在本轮暂存、且未被并发保护（早于预检暂存或更新时间未知）的已发布行。
     */
    @Modifying
    @Query("DELETE FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
            + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey) "
            + "AND NOT EXISTS (SELECT 1 FROM ConfigStagingRow s WHERE s.taskId = :taskId "
            + "AND s.defCode = r.defCode AND s.scopeType = r.scopeType "
            + "AND ((s.scopeKey IS NULL AND r.scopeKey IS NULL) OR s.scopeKey = r.scopeKey) "
            + "AND s.rowKey = r.rowKey) "
            + "AND (:importedAt IS NULL OR r.updatedAt IS NULL OR r.updatedAt < :importedAt)")
    int deleteRangeExcludingStaged(@Param("defCode") String defCode,
                                   @Param("scopeType") String scopeType,
                                   @Param("scopeKey") String scopeKey,
                                   @Param("taskId") Long taskId,
                                   @Param("importedAt") LocalDateTime importedAt);

    /**
     * 已发布行数（定义删除的"有数据禁止删除"检查 / 导出作业分母预估）。
     */
    long countByDefCode(String defCode);
}
