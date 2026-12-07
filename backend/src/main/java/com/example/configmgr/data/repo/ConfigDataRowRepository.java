package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.ConfigDataRow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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

    @Query("SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode AND r.scopeType = :scopeType "
            + "AND ((:scopeKey IS NULL AND r.scopeKey IS NULL) OR r.scopeKey = :scopeKey) "
            + "ORDER BY r.rowKey")
    List<ConfigDataRow> findRowsInScope(@Param("defCode") String defCode,
                                        @Param("scopeType") String scopeType,
                                        @Param("scopeKey") String scopeKey);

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
     * 已发布行数（定义删除的"有数据禁止删除"检查 / 导出作业分母预估）。
     */
    long countByDefCode(String defCode);
}
