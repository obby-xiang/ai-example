package com.example.configmgr.task.repo;

import com.example.configmgr.task.entity.TaskFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface TaskFileRepository extends JpaRepository<TaskFile, Long> {
    List<TaskFile> findByTaskId(Long taskId);
    List<TaskFile> findByTaskIdAndFileType(Long taskId, String fileType);

    /**
     * 只取指定任务指定文件类型的 defCode 列（按 id 升序），不加载 storagePath / CLOB 等无关列。
     */
    @Query("SELECT f.defCode FROM TaskFile f WHERE f.taskId = :taskId AND f.fileType = :fileType ORDER BY f.id ASC")
    List<String> findDefCodesByTaskIdAndFileType(@Param("taskId") Long taskId, @Param("fileType") String fileType);
    Optional<TaskFile> findByTaskIdAndDefCodeAndFileType(Long taskId, String defCode, String fileType);
    boolean existsByStoragePath(String storagePath);
    List<TaskFile> findByTaskIdAndFileTypeAndStoragePath(Long taskId, String fileType, String storagePath);
    List<TaskFile> findByTaskIdAndFileTypeAndOriginalPath(Long taskId, String fileType, String originalPath);
    void deleteByTaskId(Long taskId);
    void deleteByTaskIdAndDefCode(Long taskId, String defCode);
}
