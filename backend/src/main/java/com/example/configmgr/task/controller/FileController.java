package com.example.configmgr.task.controller;

import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelTemplateBuilder;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileUploadService;
import com.example.configmgr.file.StoredFile;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.IterableUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Slf4j
@RestController
@RequestMapping("/api/tasks/{taskId}/files")
@RequiredArgsConstructor
public class FileController {

    private final FileStorageService fileStorage;
    private final TaskFileRepository taskFileRepository;
    private final TaskItemRepository taskItemRepository;
    private final TaskRepository taskRepository;
    private final DefinitionService definitionService;
    private final ExcelTemplateBuilder templateBuilder;
    private final TaskService taskService;
    private final FileUploadService fileUploadService;

    /**
     * 配置上传（JSON）：{@code kind}（EXCEL/ZIP）+ {@code fileIds} + {@code defCodes}。
     * 先经 POST /api/files 取得字符串 fileId，再在此完成校验、CAS 消费与 TaskFile 写入。
     */
    @PostMapping("/upload")
    @Transactional
    public ApiResponse<Map<String, Object>> upload(@PathVariable Long taskId,
                                                   @RequestBody UploadRequest request) throws Exception {
        Task task = lockTask(taskId);
        taskService.assertReviewInputUnlocked(task);
        return ApiResponse.ok(fileUploadService.uploadToTask(task, request.kind(), request.fileIds(),
                request.defCodes()));
    }

    /**
     * 配置上传 JSON 请求体。
     */
    public record UploadRequest(
            @JsonProperty("kind") String kind,
            @JsonProperty("fileIds") List<String> fileIds,
            @JsonProperty("defCodes") List<String> defCodes) {
    }

    @GetMapping("/{defCode}")
    public ResponseEntity<byte[]> download(@PathVariable Long taskId,
                                           @PathVariable String defCode) throws Exception {
        Optional<TaskFile> fileOpt = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, defCode, "EXPORT");
        if (fileOpt.isEmpty()) {
            fileOpt = taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD");
        }
        if (fileOpt.isEmpty()) {
            throw ResourceNotFoundException.of("File", defCode);
        }
        return xlsxResponse(fileOpt.get(), defCode);
    }

    @GetMapping("/{defCode}/upload")
    public ResponseEntity<byte[]> downloadUpload(@PathVariable Long taskId,
                                                 @PathVariable String defCode) throws Exception {
        TaskFile file = taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseThrow(() -> ResourceNotFoundException.of("Upload file", defCode));
        return xlsxResponse(file, defCode);
    }

    @PutMapping("/{defCode}")
    @Transactional
    public ApiResponse<?> save(@PathVariable Long taskId,
                               @PathVariable String defCode,
                               @RequestBody byte[] data) throws Exception {
        Task task = lockTask(taskId);
        taskService.assertReviewInputUnlocked(task);
        Optional<TaskFile> fileOpt = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, defCode, "EXPORT");
        if (fileOpt.isEmpty()) {
            fileOpt = taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD");
        }
        TaskFile tf;
        String previousKey = null;
        if (fileOpt.isEmpty()) {
            tf = new TaskFile();
            tf.setTaskId(taskId);
            tf.setDefCode(defCode);
            tf.setFileType("EXPORT");
        } else {
            tf = fileOpt.get();
            previousKey = tf.getStoragePath();
        }
        writeTaskFileContent(taskId, defCode, tf, data, previousKey);
        return ApiResponse.ok();
    }

    @PutMapping("/{defCode}/upload")
    @Transactional
    public ApiResponse<?> saveUpload(@PathVariable Long taskId,
                                     @PathVariable String defCode,
                                     @RequestBody byte[] data) throws Exception {
        Task task = lockTask(taskId);
        taskService.assertReviewInputUnlocked(task);
        TaskFile tf = taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseThrow(() -> ResourceNotFoundException.of("Upload file", defCode));
        writeTaskFileContent(taskId, defCode, tf, data, tf.getStoragePath());
        return ApiResponse.ok();
    }

    private ResponseEntity<byte[]> xlsxResponse(TaskFile file, String fallbackDefCode) throws Exception {
        byte[] bytes = fileStorage.read(file.getStoragePath());
        String filename = URLEncoder.encode(ObjectUtils.getIfNull(file.getFileName(),
                () -> fallbackDefCode + ".xlsx"), StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + filename)
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
    }

    private void writeTaskFileContent(Long taskId, String defCode, TaskFile tf, byte[] data, String previousKey)
            throws IOException {
        // 一律写新键再换引用：就地覆盖会让"回滚"回到不了旧内容（盘上是新内容、库是旧元数据）。
        StoredFile stored = fileStorage.allocate(".xlsx");
        // 先登记回滚回收、再写盘：写盘中途 IOException 留下的半截文件同样要被回收（M3）。
        fileStorage.deleteAfterRollback(stored.key());
        fileStorage.write(stored.path(), data);
        tf.setStoragePath(stored.key());
        if (previousKey != null && Strings.CS.equals(previousKey, tf.getOriginalPath())) {
            // originalPath 原本指向即将被删的旧件：让它跟随存活件，别留悬空引用（M4）。
            tf.setOriginalPath(stored.key());
        }
        try {
            // 显式 flush：与在途导出作业撞 @Version 时异常在这里发生，才能映射成 409 而不是提交期 500。
            taskFileRepository.saveAndFlush(tf);
        } catch (ObjectOptimisticLockingFailureException e) {
            // 版本冲突 = 并发写同一行（典型：导出作业刚更新了该 EXPORT 行）。数据面无一行落库，
            // 新件随回滚回收、旧件与旧引用原样保留；给客户端可重试的 409。
            log.warn("File save conflicted with concurrent update taskId={} defCode={}", taskId, defCode, e);
            throw new ConflictException(ErrorCodes.ILLEGAL_STATE,
                    "The file is being written concurrently, possibly by an export job for this definition; "
                            + "please retry later", e);
        } catch (DataIntegrityViolationException e) {
            // 预检后任务被并发删除：FK 拒绝落行。新件从未被引用，直接删；旧件未动。
            log.warn("File save failed because task is unavailable taskId={} defCode={}", taskId, defCode, e);
            fileStorage.delete(stored.key());
            throw ResourceNotFoundException.of("Task", taskId, e);
        }
        if (previousKey != null && ObjectUtils.notEqual(previousKey, stored.key())) {
            fileStorage.deleteAfterCommit(previousKey);
        }
    }

    @GetMapping("/download-all")
    public ResponseEntity<byte[]> downloadAll(@PathVariable Long taskId) throws Exception {
        List<TaskFile> files = taskFileRepository.findByTaskId(taskId).stream()
                .filter(f -> Strings.CS.equals("EXPORT", f.getFileType())
                        || Strings.CS.equals("UPLOAD", f.getFileType()))
                .toList();
        byte[] zip = buildZip(taskId, files);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=export-" + taskId + ".zip")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(zip);
    }

    /**
     * 下载勾选的文件：<b>单个编码回该文件本身的字节</b>，多编码才打包 zip。
     *
     * <p>修复前不论命中几个文件一律 {@code buildZip}：单编码下载回的是"再包一层的 zip"，
     * 字节与库里的文件不同（多实例验收 shared-file-download：A 上传 sha256=4172fd…、
     * B 下载 sha256=2207a8…），而响应头仍声称 xlsx —— 调用方按字节比对、按类型解析都会错。
     * 前端 {@code api/tasks.ts#downloadSelected} 的契约本来就是"单个 xlsx 或 zip"。
     *
     * <p>每个编码只取<b>一个</b>文件（EXPORT 优先、回退 UPLOAD，与 {@code GET /files/{defCode}}
     * 同一优先级）：修复前同一编码若同时存在 EXPORT 与 UPLOAD 行，zip 里会出现两个同名 entry。
     */
    @GetMapping("/download")
    public ResponseEntity<byte[]> downloadSelected(@PathVariable Long taskId,
                                                   @RequestParam List<String> codes) throws Exception {
        List<TaskFile> selected = selectOnePerCode(taskFileRepository.findByTaskId(taskId), codes);
        if (CollectionUtils.isEmpty(selected)) {
            throw ResourceNotFoundException.of("Export file", StringUtils.join(codes, ","));
        }
        if (CollectionUtils.size(selected) == 1) {
            TaskFile only = selected.getFirst();
            byte[] bytes = fileStorage.read(only.getStoragePath());
            String filename = ObjectUtils.getIfNull(only.getFileName(), () -> only.getDefCode() + ".xlsx");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(bytes);
        }
        byte[] zip = buildZip(taskId, selected);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode("export-selected-" + taskId + ".zip",
                                StandardCharsets.UTF_8))
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(zip);
    }

    /**
     * 每个请求编码挑一个文件（EXPORT 优先、回退 UPLOAD；保持请求顺序、编码去重）。
     */
    private static List<TaskFile> selectOnePerCode(List<TaskFile> taskFiles, List<String> codes) {
        List<TaskFile> selected = new ArrayList<>();
        for (String code : codes) {
            if (IterableUtils.matchesAny(selected, f -> Strings.CS.equals(f.getDefCode(), code))) {
                continue;
            }
            TaskFile pick = IterableUtils.find(taskFiles,
                    f -> Strings.CS.equals(code, f.getDefCode()) && Strings.CS.equals("EXPORT", f.getFileType()));
            if (pick == null) {
                pick = IterableUtils.find(taskFiles,
                        f -> Strings.CS.equals(code, f.getDefCode()) && Strings.CS.equals("UPLOAD", f.getFileType()));
            }
            if (pick != null) {
                selected.add(pick);
            }
        }
        return selected;
    }

    private byte[] buildZip(Long taskId, List<TaskFile> files) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        // 显式 UTF-8：中文文件名在 Windows 压缩工具下不乱码
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (TaskFile tf : files) {
                String name = ObjectUtils.getIfNull(tf.getFileName(), () -> tf.getDefCode() + ".xlsx");
                zos.putNextEntry(new ZipEntry(name));
                zos.write(fileStorage.read(tf.getStoragePath()));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    @GetMapping("/templates")
    public ResponseEntity<byte[]> downloadTemplates(@PathVariable Long taskId,
                                                    @RequestParam(required = false) List<String> codes) throws Exception {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        List<TaskItem> items = taskItemRepository.findByTaskIdOrderBySortOrder(taskId);
        List<String> targetCodes = CollectionUtils.isNotEmpty(codes) ? codes
                : items.stream().map(TaskItem::getDefCode).toList();

        if (CollectionUtils.size(targetCodes) == 1) {
            var def = definitionService.findByCode(targetCodes.getFirst());
            byte[] bytes = templateBuilder.build(def);
            String filename = URLEncoder.encode(def.getCode() + "_" + def.getName() + ".xlsx", StandardCharsets.UTF_8);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + filename)
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(bytes);
        }

        // Multiple: zip
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (String code : targetCodes) {
                var def = definitionService.findByCode(code);
                byte[] tmpl = templateBuilder.build(def);
                zos.putNextEntry(new ZipEntry(code + "_" + def.getName() + ".xlsx"));
                zos.write(tmpl);
                zos.closeEntry();
            }
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=templates-" + taskId + ".zip")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(bos.toByteArray());
    }

    /**
     * 写盘前锁任务行（而不是只 exists 一次）。
     *
     * <p>只 exists 仍有 C1 同类窗口：INSERT 已发出未提交 → 删除提交看不到 → INSERT 后提交成孤儿；
     * H2 FK 不挡这个窗口。与 TaskService.delete 共用 task 行锁后，先写则删除等待并级联，
     * 先删则这里拿不到任务行直接 404。FK 冲突的兜底仍由各写入点 catch 后映射 404。
     */
    private Task lockTask(Long taskId) {
        return taskService.lockForUpdate(taskId);
    }
}
