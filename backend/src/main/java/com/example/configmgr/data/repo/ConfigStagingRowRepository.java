package com.example.configmgr.data.repo;

import com.example.configmgr.data.entity.ConfigStagingRow;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 暂存行仓储。
 *
 * <p>{@link Modifying} 删除方法不自行开启事务，调用方必须处于写事务中：
 * {@code ImportJobRunner#run}、{@code TaskService#delete}、{@code DefinitionService#delete}
 * 均带 {@code @Transactional}。
 */
public interface ConfigStagingRowRepository extends JpaRepository<ConfigStagingRow, Long> {
    List<ConfigStagingRow> findByTaskIdAndDefCode(Long taskId, String defCode);

    List<ConfigStagingRow> findByTaskId(Long taskId);

    List<ConfigStagingRow> findByTaskIdOrderByIdAsc(Long taskId);

    long countByTaskIdAndDefCode(Long taskId, String defCode);

    long countByTaskId(Long taskId);

    @Modifying
    @Query("DELETE FROM ConfigStagingRow r WHERE r.taskId = :taskId AND r.defCode = :defCode")
    void deleteByTaskIdAndDefCode(@Param("taskId") Long taskId, @Param("defCode") String defCode);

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
