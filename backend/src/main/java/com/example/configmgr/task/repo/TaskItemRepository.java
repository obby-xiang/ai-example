package com.example.configmgr.task.repo;

import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TaskItemRepository extends JpaRepository<TaskItem, Long> {
    List<TaskItem> findByTaskIdOrderBySortOrder(Long taskId);

    Optional<TaskItem> findByTaskIdAndDefCode(Long taskId, String defCode);

    void deleteByTaskId(Long taskId);

    @Modifying
    @Query("DELETE FROM TaskItem i WHERE i.taskId = :taskId AND i.defCode NOT IN :codes")
    void deleteByTaskIdAndDefCodeNotIn(@Param("taskId") Long taskId, @Param("codes") List<String> codes);

    /**
     * 清空任务的配置项选择（用户明确清空）。
     *
     * <p>必须是 bulk DELETE：派生删除会先把子行加载成受管实体再逐条删除，父 {@code Task.items}
     * 仍持有这些实例，随后保存父实体会把它们按原 id 重新写回，"清空"静默失效。与非空分支
     * {@link #deleteByTaskIdAndDefCodeNotIn} 用同一种删除原语，两条分支语义才一致。
     */
    @Modifying
    @Query("DELETE FROM TaskItem i WHERE i.taskId = :taskId")
    void deleteAllByTaskId(@Param("taskId") Long taskId);

    /**
     * 有多少"未终态任务"选中了该配置（定义删除的被引用检查）：
     * 这类任务的检查/导入/发布作业随后仍会按 defCode 取定义，删掉即任务中途断裂。
     */
    @Query("SELECT COUNT(i) FROM TaskItem i, Task t WHERE t.id = i.taskId "
            + "AND i.defCode = :defCode AND t.status = :status")
    long countByDefCodeAndTaskStatus(@Param("defCode") String defCode, @Param("status") Task.TaskStatus status);
}
