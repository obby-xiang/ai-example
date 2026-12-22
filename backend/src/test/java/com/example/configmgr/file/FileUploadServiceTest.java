package com.example.configmgr.file;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileUploadServiceTest {

    private static final long TASK_ID = 41L;

    private final AppProperties appProperties = new AppProperties();

    private final FileStorageService fileStorage = new FileStorageService(this.appProperties);

    private final FileUploadMetadataStore metadataStore = mock(FileUploadMetadataStore.class);

    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final FileUploadService service = new FileUploadService(this.fileStorage, this.metadataStore,
            this.taskFileRepository, this.definitionService);

    private Path storageRoot;

    @BeforeEach
    void setUp() throws Exception {
        this.storageRoot = Files.createTempDirectory("upload-service-test-");
        this.appProperties.getFile().setStoragePath(this.storageRoot.toString());
        when(this.definitionService.findByCode(anyString())).thenReturn(new ConfigDefinition());
    }

    @AfterEach
    void tearDown() throws Exception {
        try (var walk = Files.walk(this.storageRoot)) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void countAndShapeValidationRejectsBeforeAnyConsume() throws Exception {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of(), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of("f1", "f2"), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL",
                    List.of("f1", "f2", "f3"), List.of("A", "B")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of("f1", "f1"), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "ZIP", List.of("f1", "f2"), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "OTHER", List.of("f1"), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void unmatchedFileNameOrDuplicateDefCodeRejectsWholeBatchWithoutWrites() throws Exception {
        String fileId = storeRealFile("B.xlsx", "content");
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata(1L, 101L, fileId, "B.xlsx");
        when(this.metadataStore.find(1L, 101L, fileId)).thenReturn(Optional.of(metadata));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of(fileId), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);

            String firstId = storeRealFile("A_1.xlsx", "one");
            String secondId = storeRealFile("A_2.xlsx", "two");
            when(this.metadataStore.find(1L, 101L, firstId))
                    .thenReturn(Optional.of(metadata(1L, 101L, firstId, "A_1.xlsx")));
            when(this.metadataStore.find(1L, 101L, secondId))
                    .thenReturn(Optional.of(metadata(1L, 101L, secondId, "A_2.xlsx")));
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL",
                    List.of(firstId, secondId), List.of("A", "B")))
                    .isInstanceOf(ConflictException.class);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
        verify(this.taskFileRepository, never()).save(any(TaskFile.class));
    }

    @Test
    void successConsumesSettlesMetadataAndKeepsTakenOverBytes() throws Exception {
        String fileId = storeRealFile("A.xlsx", "payload");
        FileUploadMetadataStore.FileUploadMetadata metadata = metadata(1L, 101L, fileId, "A.xlsx");
        when(this.metadataStore.find(1L, 101L, fileId)).thenReturn(Optional.of(metadata));
        when(this.metadataStore.consume(eq(metadata), eq(TASK_ID), eq("A"), eq("EXCEL"), anyString()))
                .thenAnswer(invocation -> new FileUploadMetadataStore.ConsumeResult(
                        FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED, metadata));
        when(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(TASK_ID, "A", "UPLOAD"))
                .thenReturn(Optional.empty());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            var result = this.service.uploadToTask(task(), "EXCEL", List.of(fileId), List.of("A"));
            assertThat(result.get("count")).isEqualTo(1);
            assertThat(result.get("defCode")).isEqualTo("A");
            assertThat(result.get("fileName")).isEqualTo("A.xlsx");
        }

        verify(this.taskFileRepository).save(any(TaskFile.class));
        verify(this.metadataStore).settleAndDelete(eq(metadata), eq(TASK_ID), eq("A"), anyString());
        verify(this.metadataStore, never()).release(any(), anyLong(), anyString());
        assertThat(this.fileStorage.resolve(fileId)).exists();
    }

    @Test
    void identicalTargetReplayReturnsExistingFileWithoutConsuming() throws Exception {
        String fileId = "replay-key.xlsx";
        TaskFile existing = new TaskFile();
        existing.setTaskId(TASK_ID);
        existing.setDefCode("A");
        existing.setFileType("UPLOAD");
        existing.setStoragePath(fileId);
        existing.setOriginalPath(fileId);
        existing.setFileName("A.xlsx");
        when(this.metadataStore.find(1L, 101L, fileId)).thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(TASK_ID, "UPLOAD", fileId))
                .thenReturn(List.of(existing));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            var result = this.service.uploadToTask(task(), "EXCEL", List.of(fileId), List.of("A"));
            assertThat(result).containsOnlyKeys("defCode", "fileName", "fileId", "matchedFiles", "unmatchedFiles", "count")
                    .containsEntry("defCode", "A")
                    .containsEntry("fileName", "A.xlsx")
                    .containsEntry("fileId", fileId)
                    .containsEntry("matchedFiles", List.of(Map.of("defCode", "A", "fileName", "A.xlsx")))
                    .containsEntry("unmatchedFiles", List.of())
                    .containsEntry("count", 1);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of(fileId), List.of("B")))
                    .isInstanceOf(ConflictException.class);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void zipReplayRestoresPersistedUnmatchedFactsAndCompleteResponse() throws Exception {
        String zipFileId = "replay-zip-unmatched.zip";
        String unmatchedJson = "[\"NOT_AN_EXCEL.txt（非 Excel 文件）\",\"UNKNOWN.xlsx（无法匹配配置编码）\"]";
        TaskFile first = zipRow(zipFileId, "A", "A.xlsx", "entry-a.xlsx", unmatchedJson);
        TaskFile second = zipRow(zipFileId, "B", "B.xlsx", "entry-b.xlsx", unmatchedJson);
        when(this.metadataStore.find(1L, 101L, zipFileId)).thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(TASK_ID, "UPLOAD", zipFileId))
                .thenReturn(List.of(first, second));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            var result = this.service.uploadToTask(task(), "ZIP", List.of(zipFileId), List.of("A", "B"));
            assertThat(result).containsOnlyKeys("fileId", "matchedFiles", "unmatchedFiles", "count")
                    .containsEntry("fileId", zipFileId)
                    .containsEntry("matchedFiles", List.of(
                            Map.of("defCode", "A", "fileName", "A.xlsx"),
                            Map.of("defCode", "B", "fileName", "B.xlsx")))
                    .containsEntry("unmatchedFiles", List.of(
                            "NOT_AN_EXCEL.txt（非 Excel 文件）",
                            "UNKNOWN.xlsx（无法匹配配置编码）"))
                    .containsEntry("count", 2);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void zipReplayFailsClosedOnInvalidPersistedUnmatchedFactsWithoutConsuming() throws Exception {
        String zipFileId = "replay-zip-invalid.zip";
        when(this.metadataStore.find(1L, 101L, zipFileId)).thenReturn(Optional.empty());
        List<String> invalidPayloads = List.of(
                "null",
                "{broken",
                "{}",
                "\"text\"",
                "42",
                "[\"ok.txt\",7]",
                "[\"ok.txt\",null]",
                "[\"ok.txt\",\"\"]",
                "[\"ok.txt\",\"   \"]",
                "[] trailing");

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            for (String invalid : invalidPayloads) {
                TaskFile row = zipRow(zipFileId, "A", "A.xlsx", "entry-a.xlsx", invalid);
                when(this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(TASK_ID, "UPLOAD", zipFileId))
                        .thenReturn(List.of(row));
                assertThatThrownBy(() -> this.service.uploadToTask(task(), "ZIP", List.of(zipFileId), List.of("A")))
                        .as("invalid V11 unmatched JSON: %s", invalid)
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void crossKindReplayNeverHitsSettledFileOfAnotherKind() throws Exception {
        String excelFileId = "replay-excel.xlsx";
        TaskFile excelRow = new TaskFile();
        excelRow.setTaskId(TASK_ID);
        excelRow.setDefCode("A");
        excelRow.setFileType("UPLOAD");
        excelRow.setStoragePath(excelFileId);
        excelRow.setOriginalPath(excelFileId);
        excelRow.setFileName("A.xlsx");
        when(this.metadataStore.find(1L, 101L, excelFileId)).thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(TASK_ID, "UPLOAD", excelFileId))
                .thenReturn(List.of(excelRow));
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(TASK_ID, "UPLOAD", excelFileId))
                .thenReturn(List.of(excelRow));

        String zipFileId = "replay-zip.zip";
        TaskFile zipRow = new TaskFile();
        zipRow.setTaskId(TASK_ID);
        zipRow.setDefCode("A");
        zipRow.setFileType("UPLOAD");
        zipRow.setStoragePath("extracted-entry.xlsx");
        zipRow.setOriginalPath(zipFileId);
        zipRow.setFileName("A.xlsx");
        zipRow.setUnmatchedFilesJson("[]");
        when(this.metadataStore.find(1L, 101L, zipFileId)).thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndOriginalPath(TASK_ID, "UPLOAD", zipFileId))
                .thenReturn(List.of(zipRow));
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(TASK_ID, "UPLOAD", zipFileId))
                .thenReturn(List.of());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "ZIP", List.of(excelFileId), List.of("A")))
                    .isInstanceOf(ConflictException.class);
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of(zipFileId), List.of("A")))
                    .isInstanceOf(ConflictException.class);
            var zipReplay = this.service.uploadToTask(task(), "ZIP", List.of(zipFileId), List.of("A"));
            assertThat(zipReplay).containsEntry("unmatchedFiles", List.of()).containsEntry("count", 1);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void missingMetadataWithNoReplayIsRejected() throws Exception {
        when(this.metadataStore.find(1L, 101L, "ghost.xlsx")).thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndFileTypeAndStoragePath(TASK_ID, "UPLOAD", "ghost.xlsx"))
                .thenReturn(List.of());
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of("ghost.xlsx"), List.of("A")))
                    .isInstanceOf(ConflictException.class);
        }
    }

    @Test
    void crossIdentityMetadataIsRejected() throws Exception {
        String fileId = storeRealFile("A.xlsx", "payload");
        FileUploadMetadataStore.FileUploadMetadata foreign = metadata(2L, 101L, fileId, "A.xlsx");
        when(this.metadataStore.find(1L, 101L, fileId)).thenReturn(Optional.of(foreign));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.service.uploadToTask(task(), "EXCEL", List.of(fileId), List.of("A")))
                    .isInstanceOf(CodedIllegalArgumentException.class);
        }
        verify(this.metadataStore, never()).consume(any(), anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void generalUploadStoresMetadataAndRejectsUnsupportedExtension() throws Exception {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            MockMultipartFile file = new MockMultipartFile("file", "A.xlsx", "application/octet-stream",
                    "hello".getBytes(StandardCharsets.UTF_8));
            String fileId = this.service.uploadGeneral(file);
            assertThat(fileId).endsWith(".xlsx");
            assertThat(this.fileStorage.resolve(fileId)).exists();
            verify(this.metadataStore).save(any(FileUploadMetadataStore.FileUploadMetadata.class));

            MockMultipartFile bad = new MockMultipartFile("file", "A.txt", "text/plain", "x".getBytes());
            assertThatThrownBy(() -> this.service.uploadGeneral(bad))
                    .isInstanceOf(CodedIllegalArgumentException.class);
        }
    }

    private String storeRealFile(String name, String content) throws Exception {
        return this.fileStorage.store(new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                name).key();
    }

    private static TaskFile zipRow(String zipFileId, String defCode, String fileName, String storagePath,
                                   String unmatchedFilesJson) {
        TaskFile row = new TaskFile();
        row.setTaskId(TASK_ID);
        row.setDefCode(defCode);
        row.setFileType("UPLOAD");
        row.setStoragePath(storagePath);
        row.setOriginalPath(zipFileId);
        row.setFileName(fileName);
        row.setUnmatchedFilesJson(unmatchedFilesJson);
        return row;
    }

    private FileUploadMetadataStore.FileUploadMetadata metadata(long tenantId, long userId, String fileId, String name)
            throws Exception {
        FileStorageService.FileDigest digest = this.fileStorage.digest(fileId);
        return new FileUploadMetadataStore.FileUploadMetadata(tenantId, userId, fileId, name, digest.size(),
                digest.sha256(), FileUploadMetadataStore.STATUS_AVAILABLE, null, null, null, null);
    }

    private static Task task() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setCurrentStep("UPLOAD");
        return task;
    }
}
